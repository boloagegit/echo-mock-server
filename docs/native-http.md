# HTTP 加速路徑

一般發行檔預設啟用 Undertow 原生 HTTP/1.1 adapter（`echo.http.transport=native`）；不需要額外建置或啟動參數。發行檔另外包含 Tomcat，只有明確設定才會啟用，見[改用 Tomcat](#改用-tomcat)。

```sh
java -jar echo-server.jar
```

原生路徑預設限制單筆 request／response 為 10 MiB、進行中請求為 512 筆、估計緩衝容量為 128 MiB，皆可調整，詳見下方容量設定。設定 `ECHO_HTTP_TRANSPORT=servlet` 後重啟即可切回原入口；資料與規則格式相同。既有部署若已明確設定 `servlet`，會繼續使用該設定。

## 共用的行為

Windows 開發與 Linux 部署使用相同的預設加速路徑；這裡的 `native` 指直接使用 Undertow API，不代表 Linux 專用程式，也不要求 WSL。Windows 開發與測試使用 `.\gradlew.bat dev`、`.\gradlew.bat check`。

PowerShell 切回 Servlet 的方式如下，設定僅作用於目前 shell 及其啟動的程序：

```powershell
$env:ECHO_HTTP_TRANSPORT = 'servlet'
.\gradlew.bat bootRun
# 停止 Echo 後，移除覆寫即可在下次啟動恢復預設加速。
Remove-Item Env:ECHO_HTTP_TRANSPORT -ErrorAction SilentlyContinue
```

原生路徑共用 `HttpMockPipeline`，包含規則快照、模板、JSON/XML 比對、情境狀態、HTTP 轉送、診斷與請求日誌。CPU／資料庫操作和回應編碼放在有上限的 worker pool；網路讀寫與延遲回應不占用 Servlet worker 等待。

`http.server.requests` 使用 Micrometer Observation，保留 method、uri、status、exception、outcome 標籤。設定 tracing bridge 時，標準 receiver tracing handler 能延續傳入的 trace parent；工作執行緒會開啟並關閉對應 scope。這不代表新增了下游 HTTP client span 或 exporter。預設發行檔沒有加入 tracing exporter。

TLS、壓縮與 graceful shutdown 使用 Spring Boot 原本的 Undertow 設定。正常關機會等待已接受的請求，並拒絕後續新請求；超過應用設定的關機期限仍可強制關閉。

## 改用 Tomcat

Spring Boot 4 不再支援 Undertow，因此 Echo 提供 Tomcat 作為可選的伺服器，讓各部署先行試用。預設仍是 Undertow。

```sh
ECHO_HTTP_SERVER=tomcat java -jar echo-server.jar
```

PowerShell 使用 `$env:ECHO_HTTP_SERVER = 'tomcat'`。移除設定後重啟即可切回，資料與規則格式相同。只接受 `undertow` 與 `tomcat`，其他值會讓啟動失敗。

`echo.http.transport`、`echo.http.native.*` 與 `echo.http.request-timeout-ms` 在兩種伺服器上意義相同：一般 mock 請求走加速路徑，特殊請求走 Servlet，容量不足、過大與逾時回相同的狀態碼。`server.undertow.max-http-post-size` 仍是整體本文上限，匯入上限與說明訊息也相同。同時處理的請求數由 `server.tomcat.threads.max` 決定（預設 200）；執行緒依負載建立與回收，`server.tomcat.threads.min-spare` 與 `server.tomcat.threads.max-queue-capacity` 沒有作用。

執行方式的差異：

- 立即回應的請求由 Tomcat 執行緒直接處理；`echo.http.native.workers` 只負責送出延遲與轉送的回應。
- Echo 以 `ForkJoinPool` 取代 Tomcat 內建的執行緒池，讓剛忙完、CPU 快取還熱的執行緒接下一個請求，減少執行緒之間的換手；啟用虛擬執行緒時（需要 Java 21）改用 Spring Boot 的設定。
- 回應每次最多寫出 32 KB（Tomcat 預設 8 KB），大型回應因此快很多。每條連線約使用 40 KB 的直接記憶體；同時保持上萬條連線時，請用 `-XX:MaxDirectMemorySize` 預留空間。
- 上傳與下載使用阻塞 I/O，緩慢的 client 會占用一條執行緒。連續 `server.tomcat.connection-timeout` 沒有進展（預設等於 `echo.http.request-timeout-ms`）或超過總期限時中斷連線，因此卡住的連線最久可能占用約兩倍期限。
- 規則處理本身超過期限時，504 會等該工作結束才送出；Undertow 會在期限到達時立即送出。
- 等待延遲或轉送回應期間，client 若先斷線，名額會保留到回應送出或期限到達。
- 正常關機時立即停止接受新連線；Undertow 會保留連接埠並回 503。已接受的請求兩者都會處理完。

呼叫端可能看到的差異：

- `Host` 名稱最後一段含底線（例如容器名稱 `echo_mock`）、或含連續的點、或以連字號開頭結尾時，Tomcat 回 400，Undertow 接受。
- 狀態列沒有說明文字，例如 `HTTP/1.1 200` 而不是 `HTTP/1.1 200 OK`。
- 標頭名稱以小寫呈現在請求紀錄，並以小寫轉送給下游。範本與條件不分大小寫，`{{request.headers.X-Name}}` 仍可使用。
- 規則自訂 `Content-Type` 時只送出一個標頭，沒有寫 charset 的值可能補上 `;charset=UTF-8`；Undertow 會同時送出自動判斷的值與自訂值。
- 規則自訂的 `Transfer-Encoding` 由 Tomcat 決定，不會重複送出。非 Latin-1 字元的自訂標頭值不會送出；Undertow 會送出亂碼。
- 可壓縮的回應多一個 `Vary: accept-encoding`。
- 伺服器直接拒絕的錯誤請求帶有簡短的 HTML 說明，Undertow 則沒有本文；過長的網址回 414 而不是 400。
- 罕見或不合規範的請求，狀態碼可能不同：不認得的 `Expect` 回 417、`CONNECT` 與不認得的 `Transfer-Encoding` 回 501、完整網址的主機與 `Host` 不一致回 400；同時帶有 `Content-Length` 與 `Transfer-Encoding` 的請求會接受並以後者為準，Undertow 則回 400。
- 登入的 `JSESSIONID` cookie 多了 `HttpOnly`。

以同一組測試驗證 Tomcat：`./gradlew test -PhttpServer=tomcat`。

## 相容性

以下請求仍交給 Servlet：HTTP/2、Upgrade、Expect（含 100-continue 握手）、HEAD／OPTIONS、SSE、表單、multipart、含編碼或特殊路徑的請求、Forwarded／X-Forwarded 標頭，以及不合法的媒體型別。HTTP/2 的串流取消仍由既有 Servlet 容器處理。

若偵測到額外的 Servlet Filter、MVC configurer、ControllerAdvice、Servlet observation convention、安全設定或非預設 context path／servlet path／編碼／open-in-view，整個 mock 路徑會保留 Servlet 處理，並記錄一次原因。允許同名 bean 覆寫時也保留 Servlet，避免替換既有安全設定後仍被原生路徑略過。內建框架元件使用明確清單；框架升級若增加未知元件，會先退回 Servlet。整合測試也檢查一般請求確實進入原生路徑，避免無聲退回造成效能退步。

已驗證受信任憑證、TLS 1.2／1.3、gzip 與 HTTP/2。測試中 Java client 必須同時提供 TLS 1.2／1.3 的 cipher offer 才能與目前 Undertow 協商 h2，實際連線仍為 TLS 1.3；僅提供 TLS 1.3 的該 client 會降回 HTTP/1.1。沒有關閉憑證或主機名稱驗證來迴避此差異。

## 容量設定

| 設定 | 預設 | 用途 |
|---|---:|---|
| `echo.http.native.workers` | 繼承 `server.undertow.threads.worker`（預設 32） | pipeline 與編碼執行緒 |
| `echo.http.native.max-requests` | 512 | 含延遲與轉送在內的進行中請求上限 |
| `echo.http.native.max-body-bytes` | 10485760 | 單筆 request／response 的編碼 bytes 上限 |
| `echo.http.native.max-buffered-bytes` | 134217728 | adapter 為讀取、解碼與編碼保留的估計總容量 |
| `echo.http.native.max-forwarding-bodies` | 8 | 同時讀取至傳送結束的分段轉送回應數；其餘非阻塞等待 |
| `echo.http.native.segmented-forwarding-enabled` | true | 符合條件的 UTF-8 HTTP 轉送回應保留分段 bytes；false 在重啟後使用文字通路 |
| `echo.http.request-timeout-ms` | 40000 | 從接收請求至回應傳送完成的總期限，包含上傳、排隊、pipeline 與延遲 |

容量不足回 503，request 過大回 413，response 過大回 502，非同步回應逾時回 504。尚未讀完的 HTTP/1 request 拒絕後關閉連線，不為了重用連線而等待惡意或卡住的上傳。Servlet fallback 使用原本的 Servlet／轉送限制，不共用原生 admission 計數。

本文使用 Undertow 非阻塞接收：等待上傳資料時不占用應用工作執行緒。期限使用該連線的
I/O 執行緒計時，並持續到回應送完；客戶端停止讀取，也會釋放名額與緩衝。尚未送出回應且
本文已完整收到時，逾時回 504；本文未收完或回應已送出一部分時，逾時關閉連線。
過期排隊工作會移出佇列。已開始的 CPU／資料庫操作無法安全地強制中斷，其請求名額與已保留的本文額度會繼續占用，直到工作實際退出；非同步轉送完成後的 pipeline／listener 處理也納入相同計帳。取消與期限檢查會阻止已觀察到取消後的後續階段，已提交的紀錄或情境狀態不回滾。
極慢的一般下載須調整總期限；明確要求 SSE 的請求仍走原有 Servlet 路徑。

資源監控提供 `nativeWorkerActive` 與 `nativeWorkerCapacity`，用來確認實際忙碌的工作執行緒；`nativeDrainingRequests` 表示連線已結束、仍有工作尚未退出的請求數。這些請求仍包含在 `nativeActive` 與已保留的緩衝用量中；非同步完成處理也可能占用額度，即使 native worker 已空閒。

轉送回應的解碼儲存量在讀取前逐步預留；完成解碼後，字串的估計額度會保留到排隊與送出結束。這補上了下游讀完、worker 尚未處理回應時的計算缺口，因此大型回應在容量不足時可能較早收到 503。超過 256 Ki 個 UTF-16 code unit 且 UTF-8 不膨脹的一般回應，使用最多八個 32 KiB bytes 緩衝批次送出，另有預檢與 chars 緩衝，估計預留共約 324 KiB；送完上一組才重用。非 ASCII 與小回應保留 JDK 較快的一次編碼路徑，配置前會保留暫存陣列的保守額度，完成後縮到實際送出大小。兩條路徑都在送出標頭前確認完整 UTF-8 長度與上限。

緩衝容量是 adapter 的保守預留，不是整個 JVM heap 的硬上限：共用規則、模板產生中的字串、日誌、TLS、資料庫與下游 client 仍有各自的記憶體需求。這個逾時也不是對同步 CPU／資料庫工作的強制中斷。

原生 HTTP 轉送可將合法 UTF-8 回應保留在最多 32 KiB 的自有 heap 分段中，完成接收、字元驗證及大小檢查後才送出，省去完整字串的合併與重新編碼。已知 Content-Length 的小回應保留既有文字通路；非 UTF-8、非法 UTF-8、204／304、需要全文的 `ServeEventListener` 也保留文字處理與原有替換行為。JMS、Servlet、mock／template／fault 不使用此通路。

請求紀錄只解碼設定上限所需的前綴，維持 UTF-16 code unit 截斷與 `...(truncated)` 標記；不存本文或停用紀錄時不建立回應文字快照。背景 LogTask 只接收文字快照，不保留整份分段本文。未知 listener 預設需要全文；只有明確不使用回應本文，或透過 `ServeEvent.responseBodyForCapture(maxChars)` 擷取有限前綴的 listener，才可將 `requiresFullResponseBody()` 覆寫為 false。

讀取與 listener 執行期間保留保守額度，原生 sender 接手後改為分段容量與 metadata 的估計用量，直到送出或取消後的工作實際退出才釋放。分段以每批最多 256 KiB 交給 Undertow 非阻塞寫入；內容驗證已完成，後續批次仍在有限的 worker 準備，再交給 I/O 執行緒送出；傳送結束或失敗時清除 sender 持有的本文參照。容量不足仍回 503，不以文字 fallback 繞過限制；高併發的大本文仍需依 heap 和負載量測容量。可設定 `ECHO_HTTP_NATIVE_SEGMENTED_FORWARDING_ENABLED=false` 後重啟關閉此功能；PowerShell 使用 `$env:ECHO_HTTP_NATIVE_SEGMENTED_FORWARDING_ENABLED = 'false'`。

符合此路徑的回應在收到下游標頭後，才取得本文處理名額，因此下游等待標頭的時間不占用本文名額。名額持續到傳送完成或連線取消；取消後仍在執行的同步工作，另外由原本的本文額度與 `nativeDrainingRequests` 計帳。等待使用既有的 `echo.http.forward.max-pending-requests` 與 `echo.http.forward.pool-acquire-timeout-ms`，滿載或等待逾時回 503；原生 HTTP 的總期限也包含這段等待。大量慢速的符合條件回應可能讓其他符合條件回應排隊；小型已知長度、非 UTF-8、Servlet 與 JMS 路徑不使用這組名額。`ECHO_HTTP_NATIVE_MAX_FORWARDING_BODIES` 須為正整數，重啟後生效；增加前須重新測量 heap、GC 與延遲。

可觀察的 metrics：`echo.http.native.requests`、`echo.http.native.active`、`echo.http.native.buffered.bytes`、`echo.http.native.queued`。HTTP 資源快照另提供 `utf8BodiesActive`、`utf8BodiesPending`、`utf8BodiesCapacity`。請求完成、斷線、逾時及容量拒絕皆有釋放驗證；單一清理 callback 失敗不能阻止其他 callback 釋放資源。

效能設定必須依部署量測。四核心比較使用 2 個 I/O、8 個 worker；這不是所有機器的通用最佳值。現行驗證見 [正式整合與驗證](native-http-validation-2026-10-16.md)，比較與持續負載腳本位於 [scripts/bench/2026-10-16-native](../scripts/bench/2026-10-16-native/)，歷史結果見 [效能與穩定性報告](performance-hardening-2026-10-16.md)。

上述比較腳本使用 Linux 的 `taskset` 與 cgroup v2，持續負載腳本讀取 `/proc`；請在 Linux 部署測試機執行。Windows 用來驗證開發與功能，Linux 的吞吐、延遲與資源量測才作為部署效能依據。
