# 安裝與部署

[← 文件目錄](README.md)

從單一 JAR 到 Docker、外部資料庫、多台實例搭配負載平衡，以及如何把流量導進 Echo。

## 環境需求

- 執行 JAR 需要 Java 17+；開發與 Gradle toolchain 請安裝 JDK 17
- 使用內建 Gradle wrapper（Windows 為 `gradlew.bat`，Linux 為 `./gradlew`）

## 啟動服務

```bash
# 開發模式
./gradlew dev

# 預設模式 (需登入 admin/admin)
./gradlew bootRun

# 建置 JAR
./gradlew bootJar
java -jar build/libs/echo-server-*.jar
```

Linux/macOS 的 JAR 部署可使用 `start-echo.sh`；它會在 Java 啟動前確認
SQLite 暫存目錄可寫，並套用僅限當前使用者的檔案權限。將建置完成的 JAR
複製到腳本旁並命名為 `echo.jar`，或設定 `ECHO_JAR_PATH`，之後照常傳入 Spring 參數：

```bash
./start-echo.sh
```

可用 `SQLITE_TMPDIR` 覆寫預設暫存路徑。這個設定不會改變資料庫 profile，
也不影響既有啟動方式。

Windows 開發使用 PowerShell，與 Linux 部署共用同一套程式，不需要 WSL、Git Bash 或另外安裝 Gradle。`JAVA_HOME` 與 IDE 的 Gradle JVM 請設為 JDK 17。以下指令從專案根目錄執行，建議使用 `C:\src\echo` 這類較短的本機路徑：

```powershell
.\gradlew.bat dev
# 按 Ctrl+C 停止；以下指令是各自獨立的工作。
.\gradlew.bat bootRun
.\gradlew.bat check -PtestForks=2
# clean 前先停止 Echo；Windows 會鎖住仍在使用的檔案。
.\gradlew.bat clean bootJar
if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
$echoJars = @(Get-ChildItem build/libs/echo-server-*.jar -File)
if ($echoJars.Count -ne 1) { throw 'Expected exactly one packaged Echo JAR' }
java -jar ($echoJars[0].FullName)
```

Windows 也預設啟用 HTTP 加速。PowerShell 用 `$env:ECHO_HTTP_TRANSPORT = 'servlet'` 設定切回舊入口，再重啟 Echo；用 `Remove-Item Env:ECHO_HTTP_TRANSPORT -ErrorAction SilentlyContinue` 移除覆寫後重啟，就恢復預設。完整限制與相容性見 [HTTP 加速](../native-http.md)。

Windows 建置的 Java bytecode 可在相容 Java 版本的 Linux 上執行。部署使用打包的 JAR、Linux 路徑與部署設定，本機 SQLite／Artemis 資料及 `dev` profile 不隨程式搬上去。Linux CI 與容器檢查仍負責部署驗證，效能也在 Linux 量測。首次 Gradle 建置仍需能取得依賴套件，或使用公司已備妥的套件快取。

## 資料庫 Profile

目前支援的 profile 如下：

| Profile | 資料庫 | 目前 Docker 實測基準 |
|---------|--------|----------------------|
| 未指定資料庫 profile（預設） | SQLite WAL 檔案 `./data/mockdb.sqlite` | Xerial JDBC 驅動的 SQLite 3.x |
| `sqlite` | SQLite WAL 檔案 `./mockdb.sqlite`（沿用既有部署的位置） | Xerial JDBC 驅動的 SQLite 3.x |
| `postgresql` | PostgreSQL | PostgreSQL 17 |
| `mysql` | MySQL | MySQL 8.4 |
| `mariadb` | MariaDB | MariaDB 11.8 |
| `sqlserver` | SQL Server | SQL Server 2022 |
| `oracle` | Oracle | Oracle Free 23 |

表列版本是可重現的 Docker smoke test 基準，不代表每個更舊或更新的廠商版本都已認證。Echo 使用的 Hibernate 版本支援 Oracle Database 19c 以上；更舊的 Oracle 版本不在支援範圍內。

每個程序只能啟用一個資料庫 profile。`dev` 與 `test` 是非資料庫 profile，可與一個資料庫 profile 一起使用。若未啟用任何資料庫 profile，系統會使用 SQLite，資料檔為 `./data/mockdb.sqlite`（即 Docker volume 掛載點）。啟動時會拒絕多個資料庫 profile，也會拒絕 JDBC URL 廠商與所選 profile 不一致的設定。

目前各 profile 的文件與實測路徑都以「新建空資料庫」啟動為準。Profile 使用 Hibernate `ddl-auto=update` 方便建立結構；這不是通用遷移系統，也不會自動在 SQLite 與外部資料庫之間搬移既有資料。既有正式資料庫請由 DBA／平台以具版本控管的遷移方式處理，再設定 `SPRING_JPA_HIBERNATE_DDL_AUTO=validate`。

### 標準環境變數

```bash
SPRING_PROFILES_ACTIVE=postgresql \
SPRING_DATASOURCE_URL='jdbc:postgresql://db-host:5432/appdb' \
SPRING_DATASOURCE_USERNAME='app_user' \
SPRING_DATASOURCE_PASSWORD='<password>' \
SPRING_JPA_HIBERNATE_DDL_AUTO=validate \
./gradlew bootRun
```

| 變數 | 用途 |
|------|------|
| `SPRING_PROFILES_ACTIVE` | 選擇一個資料庫 profile（`sqlite`、`postgresql`、`mysql`、`mariadb`、`sqlserver` 或 `oracle`），可另外加 `dev`／`test` |
| `SPRING_DATASOURCE_URL` | 覆寫 profile 的 JDBC URL |
| `SPRING_DATASOURCE_USERNAME` | 外部資料庫使用者名稱 |
| `SPRING_DATASOURCE_PASSWORD` | 外部資料庫密碼；請透過部署平台的 secret 機制注入 |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | 目前 profile 預設為 `update`；完成受控 schema 遷移後使用 `validate` |
| `ECHO_REQUEST_LOG_ENABLED` | 設為 `false` 會停止建立請求記錄、Log Agent 與本機 spool；預設為 `true` |
| `ECHO_REQUEST_LOG_SPOOL_PATH` | 每實例本機 SQLite request-log spool 路徑；預設 `./data/request-log-spool.sqlite` |
| `ECHO_CACHE_TEMPLATE_MAX_WEIGHT_MB` | 編譯模板快取容量（MiB），預設 `16`；超大模板仍可渲染但不保留於快取 |
| `ECHO_DB_POOL_MAX_SIZE`／`ECHO_DB_POOL_MIN_IDLE` | 外部 profile 的 Hikari connection pool 大小 |

其餘 Hikari timeout 與 lifetime 設定使用 profile 檔案中的 `ECHO_DB_*` 變數。請勿在 `SPRING_PROFILES_ACTIVE` 放入多個資料庫 profile。

### 備份與 request-log spool 邊界

應用程式備份功能只處理本機 SQLite 檔案；外部資料庫 profile 會關閉此功能。PostgreSQL、MySQL／MariaDB、SQL Server 與 Oracle 的備份、PITR、保留政策及還原演練由 DBA 或平台備份服務負責。

即使主資料庫是外部資料庫，request-log 的耐久化仍會先寫入每個 Echo 實例自己的本機 SQLite spool。請將 spool 放在可寫入且具持久性的 volume，每個實例使用不同檔案；它不是共用資料庫，也不是跨實例 queue，不能取代外部資料庫的備份政策。

若要單獨量測核心規則比對與回應吞吐量，可用
`ECHO_REQUEST_LOG_ENABLED=false` 啟動 Echo。此模式會略過請求記錄物件、背景處理、資料庫寫入與本機 spool，但不會停用 mock 比對與回應。這同時會改變可觀測性與 JMS 耐久記錄的驗收條件，因此正式容量評估仍應另外測試啟用 request log 的實際部署設定。已存在的資料庫記錄仍可查詢，只有新記錄停止寫入。

搭配內附的 RPS 腳本時，請加上 `--request-log-disabled`，避免等待刻意不啟動的 Log Agent queue：

```bash
ECHO_REQUEST_LOG_ENABLED=false java -jar build/libs/echo-server-*.jar
python3 scripts/stress-test-rps.py http://localhost:8080 10 20 \
  --request-log-disabled
```

`ddl-auto=update` 只適合新空資料庫或開發初始化，不是有版本的遷移工具，也不能可靠表達所有資料庫的欄位更名、回填、型別轉換、index／constraint 變更，以及 identity／LOB／boolean／date／JSON 等廠商差異。它也需要 DDL 權限；既有資料與新增非 NULL 欄位衝突時可能啟動失敗。

## Docker RDBMS smoke test

專用的 RDBMS Compose 檔會逐一測試單一資料庫 profile，包含 readiness、API matching、大型回應持久化、重啟後持久化與日誌收集。先建置應用程式 artifact，讓 Dockerfile 可以打包，再一次選一個 profile 執行：

```bash
./gradlew bootJar
python3 scripts/test-rdbms-matrix.py --databases postgresql
```

將 `postgresql` 替換為 `sqlite`、`mysql`、`mariadb`、`sqlserver` 或 `oracle`。腳本可接受多個名稱並依序執行，但每一次 Compose 執行仍只啟用一個資料庫 profile。結果會寫在 `artifacts/rdbms-matrix/<run>/`，包括 `matrix-result.json`。

手動 smoke test：

```bash
docker compose -f docker-compose.rdbms.yml --profile postgresql up --build --wait --detach echo-postgresql
curl -fsS http://localhost:18080/api/admin/status
docker compose -f docker-compose.rdbms.yml --profile postgresql logs -f echo-postgresql
docker compose -f docker-compose.rdbms.yml --profile postgresql down --volumes --remove-orphans
```

Compose 服務只供拋棄式測試資料使用；`down --volumes` 會刪除測試 volume，不能當作外部資料庫備份。SQL Server 使用 amd64 映像，Oracle／SQL Server 可能需要額外 Docker CPU 與記憶體。

## Docker 部署

```bash
# 建置並啟動
./gradlew bootJar
docker compose up -d

# 或直接拉取 (如有推送到 registry)
docker compose pull && docker compose up -d

# 查看日誌
docker compose logs -f

# 停止
docker compose down
```

環境變數配置：
| 變數 | 預設值 | 說明 |
|------|--------|------|
| `ECHO_ADMIN_USERNAME` | admin | 管理員帳號 |
| `ECHO_ADMIN_PASSWORD` | admin | 管理員密碼 |
| `ECHO_DEFAULT_USER_ENABLED` | true | 共用測試帳號 `user`（USER 角色）。它的帳密隨公開原始碼提供；沒有人使用時請設為 `false` |
| `ECHO_REMEMBER_ME_KEY` | 空白 | 「記住登入」的簽章金鑰。空白時自動產生私有金鑰並保存在資料目錄。請勿使用舊範例值 `change-me` |
| `ECHO_ENV_LABEL` | DOCKER | 環境標籤 |
| `ECHO_UI_ACCENT` | teal | 介面主色：`teal`（青綠）或 `blue`（藍），用來區分不同部署環境（例如 SIT 青綠、UAT 藍） |
| `ECHO_UI_EASTER_EGG` | true | 介面彩蛋（輸入 ↑↑↓↓←→←→AB 或快速連點 Echo 圖示 5 下開啟小遊戲）；正式環境可設 `false` 關閉 |
| `TZ` | Asia/Taipei | 時區 |

JVM 參數在 Dockerfile 中設定（預設 `-Xms256m -Xmx512m`，OOM 時保留 heap dump 並退出），可透過 docker-compose.yml 的 `environment` 加入 `JAVA_OPTS` 覆蓋。
若產線直接用 `java -jar` 啟動，請同樣加上 `-XX:+HeapDumpOnOutOfMemoryError -XX:+ExitOnOutOfMemoryError`，記憶體不足時才會留下 heap dump 供查明原因。

## 健康檢查與恢復

用 `GET /actuator/health/liveness` 檢查程序存活，用 `GET /actuator/health/readiness` 檢查 Echo 是否具備可用的資料庫、磁碟空間與 JMS 來源 listener。兩者可匿名讀取，只回傳狀態。重啟應依據 liveness，流量導入依據 readiness。外部 broker 中斷時 readiness 回 503，liveness 保持 200，避免重新連線期間反覆重啟；broker 恢復後，Echo 不必重啟就能回到 readiness 200。

Docker 健康檢查使用 readiness。`restart: unless-stopped` 會重啟已退出的程序，包括已設定的 OOM／資料庫損壞退出；**Docker Compose 不會僅因容器被標記 unhealthy 就重啟仍在執行的程序**。若部署要求程序無回應時自動重啟，需要由監管程序／編排平台以 liveness、逾時與連續失敗門檻判斷。不要只因 readiness 失敗就重啟；應用程式也不會因探針失敗而強制中斷交易。

容器直接以 Java 作為 PID 1，停止訊號會送到 JVM；Compose 預留 60 秒關閉。若交易或關閉時備份需要更久，應調整寬限時間。強制終止仍可能中斷備份，而開始複製前的空間檢查無法替其他程序保留磁碟額度。仍需保留排程產生且驗證有效的快照並實測復原，不能只依賴關閉時備份。資料掛載點應容納主資料庫、spool、broker 資料、日誌、新快照及保留快照，見[備份限制與健康設定](configuration.md#健康檢查)。

Compose 將 `/app/data` 放在 `echo-data`、`/app/backups` 放在 `echo-backups`，容器重建後兩者仍保留。映像會建立這兩個目錄並授予非 root 使用者寫入權，readiness 檢查 `/app/data` 的剩餘空間。既有容器若只把備份放在容器可寫層，重建前應先匯出 `/app/backups`，再匯入備份 volume。`docker compose down --volumes` 會刪除這些 volume，不可用於需要保留資料的部署升級。

```bash
curl --fail http://localhost:8080/actuator/health/liveness
curl --fail http://localhost:8080/actuator/health/readiness
```

Windows／PowerShell 可使用 `Invoke-RestMethod http://localhost:8080/actuator/health/readiness`。開發使用相同端點與檔案系統 API，不需要 Linux shell 或 Docker。

## 選用功能

以下使用者功能預設關閉，可依部署需求開啟：

| 環境變數 | 預設值 | 說明 |
|----------|--------|------|
| `ECHO_BULK_IMPORT_EXPORT_ENABLED` | `false` | 顯示並啟用批次匯入／匯出操作 |
| `ECHO_ISSUE_REPORTING_ENABLED` | `false` | 顯示問題回報頁面並啟用其 API；既有回報資料保留 |
| `ECHO_SCENARIOS_ENABLED` | `false` | 啟用 Scenario 狀態機規則與管理功能 |

也可在部署設定檔設定 `echo.features.issue-reporting-enabled: true` 啟用問題回報，
修改後須重新啟動 Echo。關閉時隱藏導覽入口，直接進入 `#/issues` 會返回規則列表，
已登入使用者呼叫問題回報 API 會得到 404；不刪除既有資料，開啟後沿用原本權限。

### 匯入大小上限

批次匯入可接受比其他管理請求更大的檔案，一般 2000 筆規則的 JSON 匯出檔或 Excel
可一次匯入：

| 環境變數 | 預設值 | 適用範圍 |
|----------|--------|----------|
| `ECHO_IMPORT_MAX_JSON_SIZE` | `32MB` | JSON 規則匯入（預覽與確認）與 JSON 回應匯入 |
| `ECHO_IMPORT_MAX_FILE_SIZE` | `10MB` | Excel 與 OpenAPI 上傳 |

數值使用 Spring 大小格式，例如 `20MB`、`512KB`。超過上限的匯入在讀取前就會被拒絕，
回傳 HTTP 413、代碼 `IMPORT_TOO_LARGE`，並在 `maxBytes` 附上上限；畫面會顯示上限，
不會再誤報為未登入。其他管理請求維持 `server.undertow.max-http-post-size`（10 MB）
上限。若 Echo 前面有反向代理，代理的請求大小上限（例如 nginx 的
`client_max_body_size`）也須放寬到匯入大小。

### OpenAPI 引用安全模式

OpenAPI 匯入預設維持既有行為。管理員可設定
`ECHO_OPENAPI_LOCAL_REFERENCES_ONLY=true`，或
`echo.openapi.local-references-only: true`，重啟後只允許同一份文件內的引用。
批次匯入功能仍須另行開啟，原本的 ADMIN 權限要求也保持不變。

開啟後，指向其他網址、檔案或 classpath 資源的引用會在完整解析前被拒絕；
透過檔內指標間接藏入的外部引用也會檢查。被拒絕的預覽回傳 HTTP 400，
不會匯入部分規則。錯誤代碼包括 `OPENAPI_EXTERNAL_REFERENCE_DISABLED`、
`OPENAPI_INVALID_LOCAL_REFERENCE` 與 `OPENAPI_REFERENCE_INSPECTION_FAILED`。
一般檔內引用仍沿用原本解析器的解析與錯誤回報；範例資料中的 `$ref` 欄位不會
直接被視為引用，除非該資料本身被當成真正的引用目標。
JSON／YAML、Swagger 2 與 OpenAPI 3 都套用同一政策；JSON／Excel 規則匯入不受影響。

啟用後，OpenAPI 匯入會多一道檢查；不會重寫已儲存規則，也不更改 HTTP／JMS 比對。
若規格依賴其他檔案中的共用定義，需先整合成單一文件，或由受信任的管理員使用
原本的相容模式匯入。設回 `false` 並重啟即可恢復原行為，不需要資料庫遷移。

## 存取服務

| 服務 | URL | 說明 |
|------|-----|------|
| 管理介面 | http://localhost:8080/ | Mock 規則管理 |
| 登入頁面 | http://localhost:8080/login.html | 使用者登入 |
| Mock 端點 | http://localhost:8080/mock/** | 攔截 HTTP 請求 |
| 資料庫 | — | 預設使用 SQLite（`./data/mockdb.sqlite`）；外部資料庫請選擇唯一的資料庫 profile |

## 多實例部署

Database 模式支援多實例部署，透過 DB 同步 cache 失效事件。

### 快取同步機制

每個實例把規則、回應內容與 HTTP 轉送連線設定放在本地 Caffeine 快取，變更透過 `cache_events` 表通知：

```
實例 A 修改規則 → 在同一個交易內寫入一筆 cache_events
                          ↓
實例 B 每 N 秒輪詢 → 讀取編號更大的事件 → 清除受影響的本地快取
```

- **同步範圍**: 規則變更（依協定）、回應內容修改或刪除、HTTP 轉送連線設定變更，以及每日自動清理刪掉的規則與回應
- **輪詢間隔**: 預設 5 秒，可調整 `echo.cache.sync-interval-ms`；變更通常在這段時間內傳到其他實例
- **依事件編號而不是時間**: 各台時鐘或時區不同也不影響。跳過的編號（較晚提交的交易）最多再等 2 分鐘
- **保底機制**: 實例超過 5 分鐘無法輪詢，或事件編號重新開始時，會清空上述所有快取一次。即使漏掉通知，規則與 HTTP 轉送連線設定最晚每 `echo.cache.rules.max-age-minutes`（預設 10）分鐘、回應內容每 `echo.cache.body.max-age-minutes`（預設 60）分鐘也會重新讀取
- **事件清理**: 每小時清理 10 分鐘前的舊事件，但保留最新一筆，事件編號不會重新開始
- **效能影響**: 極小，每次輪詢只是一個主鍵範圍查詢

登入狀態存在各實例的記憶體，負載平衡器請設定同一位使用者固定導向同一台（sticky session）。JMS 多實例請見[從共用 broker 接收 JMS](jms.md#從共用-broker-接收-jms多實例)。

### 設定範例

啟動各實例前，請將 `SPRING_PROFILES_ACTIVE` 設為唯一一個資料庫 profile；只有 JDBC URL 並不會選擇資料庫廠商。以下範例使用 `postgresql`，帳密請透過環境變數或部署平台的 secret 機制提供。

```yaml
echo:
  storage:
    mode: database
  cache:
    sync-interval-ms: 10000  # 改為 10 秒 (預設 5000)

spring:
  datasource:
    url: jdbc:postgresql://db-host:5432/echo  # 共用資料庫
```

主資料庫可供規則、回應及 cache event 共用；request-log spool 仍是每個實例獨立的本機 SQLite 檔案，不可放在共用路徑。

### 啟用條件

- `echo.storage.mode=database` → 啟用快取同步
- `echo.storage.mode=file` → 停用（單實例不需要）

## 使用方式

### 直接呼叫

```bash
# 有匹配規則 → 回傳 Mock 回應
curl http://localhost:8080/mock/api/users \
  -H "X-Original-Host: api.example.com"

# 無匹配規則 → Proxy 轉發到 google.com
curl http://localhost:8080/mock/search?q=test \
  -H "X-Original-Host: google.com"
```

### 透過 Nginx 代理

```nginx
location /api/ {
    proxy_set_header X-Original-Host api.example.com;
    proxy_pass http://echo-server:8080/mock/;
}
```

### 下游 HTTPS 憑證驗證

HTTP 轉發預設維持**內網相容模式**：不驗證憑證鏈與主機名稱，讓內部網路中的
私有或自簽憑證仍可正常使用。已儲存的 HTTP 連線可在「系統設定」中個別切換為
**嚴格憑證驗證**。既有連線設定與新連線的預設值保持不變。舊有的
`X-Original-Host` 轉發仍維持相容模式；管理員可設定
`ECHO_HTTP_TLS_LEGACY_VERIFICATION_ENABLED=true` 並重啟，啟用憑證鏈與主機名稱驗證。
此開關也涵蓋舊式 Servlet 轉發用戶端，不會更改已儲存連線的驗證設定。

此預設只適合受信任的內部網路。若下游服務會經過不受信任的網路，請建立已儲存
的 HTTP 連線並開啟嚴格憑證驗證。

需要信任公司 CA 時，可設定 HTTP 專用的 Spring SSL 信任組合：

```yaml
echo:
  http:
    tls:
      legacy-verification-enabled: true # 選用；預設 false
      trust-bundle: company-http         # 預設空白；開啟驗證時沿用 JVM 的信任根
spring:
  ssl:
    bundle:
      jks:
        company-http:
          truststore:
            location: "file:/opt/echo/certs/company-ca.p12"
            password: "${ECHO_HTTP_CA_PASSWORD}"
            type: PKCS12
```

Windows 可使用 `"file:C:/Echo Config/company-ca.p12"` 這類路徑；也可透過
`ECHO_HTTP_TLS_TRUST_BUNDLE=company-http` 選取組合。HTTP 只使用其中的信任庫，
不使用用戶端私鑰、通訊協定或 cipher 設定。指定的信任根會取代 HTTP 原本的信任根，
因此需放入所有已啟用驗證之 HTTP 下游需要的 CA。

指定 CA 不會自動開啟驗證，仍須勾選個別連線的驗證選項，或開啟舊式轉發專用開關。
名稱不存在、拼錯或沒有信任庫時會拒絕啟動，不會靜默改用其他信任設定。
這些設定不修改 JVM 全域 SSL 屬性，也不更改 JMS 的信任設定。

信任資料在啟動時載入；修改設定或憑證檔案後須重啟 Echo，即使 Spring 設定了檔案監看也一樣。
回復時，還原原本的個別連線驗證選項、移除這兩項 HTTP TLS 設定與不再使用的信任組合定義，再重啟即可；
不需要資料庫遷移，也不會重寫已儲存的連線。

### 限制 `X-Original-Host` 目的地

預設（`LEGACY`）下，任何能呼叫 `/mock` 的人都能用 `X-Original-Host` 指定轉發目的地，
下游回傳的重導也會被跟隨。這樣既有的內網部署不受影響，Echo 啟動時會記錄一則警告。
若呼叫端不完全可信，可以加上限制：

```bash
# 只轉發到這些目的地；沒寫 port 視為 443。3xx 回應（含 `Location`）會直接回傳，不會跟隨。
ECHO_HTTP_ORIGINAL_HOST_MODE=ALLOWLIST
ECHO_HTTP_ORIGINAL_HOST_ALLOWED_HOSTS=api.example.com,payments.internal:8443

# 或完全關閉 X-Original-Host 轉發
ECHO_HTTP_ORIGINAL_HOST_MODE=DISABLED
```

清單項目須與標頭完全相符，格式為 `host` 或 `host:port`（不分大小寫）；不支援萬用字元或
CIDR 範圍，帶有 scheme、路徑或 `user@` 的值一律拒絕。被拒絕的請求回傳 `403`，且不會送出。
已儲存的 HTTP 連線與 Mock 回應不受影響。對應的設定屬性為
`echo.http.original-host.mode` 與 `echo.http.original-host.allowed-hosts`。

重導到其他主機或 port 時，Reactor Netty 已會移除 `Authorization`、`Cookie` 與
`Proxy-Authorization`，但其他標頭（例如 `X-Api-Key`）仍會再次送出。`ALLOWLIST` 不跟隨重導，
因此 `X-Original-Host` 轉發不會有這個情況。
