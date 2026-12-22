# 規則與匹配

[← 文件目錄](README.md)

請求怎麼找到規則、條件語法、狀態機場景與回應模板。

## HTTP 路徑寫法

| matchKey | 會符合 | 不會符合 |
|----------|--------|----------|
| `/users/me` | 只有 `/users/me` | 其他所有路徑 |
| `/users/{id}/orders` | `/users/123/orders`、`/users/abc/orders` | `/users/123`、`/users/1/2/orders` |
| `/files/{name}.json` | `/files/report.json` | `/files/report.xml` |
| `/users/*` | `/users/` 底下的所有路徑，不限層數 | `/users` |
| `/users/{id}/*` | `/users/123/` 底下的所有路徑 | `/users/123` |
| `*` | 所有路徑 | |

`{name}` 代表一個以上的任意字元，但不含 `/`。名稱可用文字、數字、`_`、`-` 與 `.`，只是方便閱讀的標籤；
大括號裡放其他內容時，一律當成一般文字。比對時不含查詢參數；經過 `%` 編碼的字元以請求送出時的樣子比對。

### 支援路徑變數之前建立的規則

舊版把大括號當成一般文字，所以 `/users/{id}` 這種規則從來不會符合正常的請求。升級後這些規則維持原樣：
要讓它們符合任意值，請在規則編輯畫面打開路徑旁的 **{ } 代表任意值**（或透過 API 設定 `"pathTemplate": true`）。
新規則預設就是開啟。透過 API 更新時若沒有帶 `pathTemplate` 且路徑不變，會保留原本的設定；
舊版匯出的 JSON 匯入後，也同樣把大括號當成一般文字。

## 規則匹配優先順序

當多個規則符合同一請求時，系統依以下順序選擇：

### 排序優先順序（數字越大越優先）

1. **matchKey 精確度** - 精確路徑優先於萬用 `*`
2. **priority 欄位** - 數字越大越優先（預設 0）
3. **路徑變數**（HTTP）- priority 相同時，`/users/{id}` 排在 `/users/me` 之後、`/users/*` 之前；變數較少的優先
4. **targetHost 精確度**（HTTP）- 有指定 host 優先於空值
5. **建立時間** - 較新的優先。`/users/me` 與 `/users/*` 之間也是由此決定；若精確路徑的規則較早建立，請給它較高的 priority

### 匹配邏輯

1. **有條件且匹配** → 立即回傳
2. **無條件規則** → 記為備用，取排序後第一個
3. 最後回傳備用規則或 null

### 範例

| 規則 | targetHost | matchKey | priority | 條件 | 排序 |
|------|------------|----------|----------|------|------|
| A | api.com | /users | 10 | type=vip | 1 |
| B | api.com | /users | 10 | (無) | 2 |
| C | (空) | /users | 10 | (無) | 3 |
| D | api.com | * | 10 | (無) | 4 |
| E | api.com | /users | 1 | (無) | 5 |

- 請求 body 含 `type=vip` → 匹配 A
- 請求 body 不含 `type=vip` → 匹配 B

停用標籤內的規則不參與匹配。

## 標籤分類

標籤用於管理規則，方便依版本或功能分類：

- **JSON 格式** - 如 `{"env":"prod","team":"payment"}`
- **批次控制** - 依標籤批次啟用/停用規則（`PUT /api/admin/rules/tag/{key}/{value}/enable|disable`）
- **快速篩選** - 在規則頁面按標籤篩選，可切換分組檢視

## Mock 規則設定

### HTTP 規則

```json
{
  "protocol": "HTTP",
  "targetHost": "api.example.com",
  "matchKey": "/users",
  "method": "GET",
  "bodyCondition": "custId=K123",
  "queryCondition": "status=active",
  "responseBody": "{\"name\": \"VIP User\"}",
  "status": 200,
  "delayMs": 100
}
```

### 在 HTTP 規則覆寫 X-Original-Host

在 HTTP 規則選擇「轉發下游」和「X-Original-Host」，再於「覆寫 X-Original-Host」填入主機或
`主機:連接埠`。規則命中後，即使請求標頭帶了不同的主機，Echo 也會轉發到規則指定的主機。
留空時由請求標頭決定目的地。實際目的地仍受 [X-Original-Host 轉發限制](install.md#限制-x-original-host-目的地)約束。

### 進階 HTTP 轉發覆寫（`forwardOverrides`）

所有 HTTP 轉發模式（`ORIGINAL_HOST`、`DEFAULT_CONNECTION`、`CONNECTION`）皆可在「進階設定」或 Rule Apply 的 `spec.forwardOverrides` 中覆寫轉發請求內容：

- `path`：覆寫轉發路徑（須以 `/` 開頭，不可含 query、fragment 或 `..`）。
- `setHeaders` / `removeHeaders`：新增、覆寫或移除請求標頭（禁止覆寫 `Host`、`Content-Length`、`Transfer-Encoding`、`Connection`、`X-Original-Host` 等傳輸關鍵標頭）。
- `setQuery` / `removeQuery`：新增、覆寫或移除查詢參數。

### JMS 規則

```json
{
  "protocol": "JMS",
  "matchKey": "ORDER.QUEUE",
  "bodyCondition": "//OrderType=VIP",
  "responseBody": "<response><status>OK</status></response>",
  "delayMs": 50
}
```

JMS 規則的 `matchKey` 就是佇列名稱；`status` 是 HTTP 回覆的狀態碼。

## 跨環境搬移規則（JSON）

兩端啟用 `ECHO_BULK_IMPORT_EXPORT_ENABLED=true`，並以 ADMIN 登入，或以 ADMIN 在「帳號管理」頁授權「匯入／匯出」的帳號登入；
其他使用者看不到資料選單，呼叫任何批次匯入匯出 API 都會得到 403。

在來源的「規則」頁資料選單選「匯出規則…」，再選範圍：全部規則、目前篩選結果，
或以「批次選取」勾選的規則。
搜尋框中以空白分隔的字詞必須全部符合，`|` 則分隔「或」的條件：`payment | order | crm`
會找出含有三者任一個的規則；`payment uat | crm` 會找出同時含 `payment` 與 `uat`，或含 `crm` 的規則。來源端需啟用要匯出的協定。

到目的環境選「匯入規則…」。對話框在三個步驟中維持同一尺寸：

1. **選擇檔案**：JSON、Excel 或 OpenAPI，此時不會寫入任何資料。預設可接受 32 MB 以內的 JSON
   與 10 MB 以內的 Excel／OpenAPI，一般 2000 筆規則的檔案足夠；詳見[匯入大小上限](install.md#匯入大小上限)。
2. **檢查規則**：逐列列出檔案中的每條規則與列號。協定、主機、方法、路徑與條件都與現有規則相同的，
   會標示「與現有規則相同」並預設不勾選；勾選後會另外新增一份，不會覆寫。無法匯入的規則會標示原因，
   請取消勾選或修正檔案。只有勾選的規則會被匯入。
3. **對應連線**：只有勾選的規則含轉發時才出現。每個來源連線會列出名稱、來源 ID 與使用它的規則，
   在這裡選擇這些規則在本環境要轉發到哪裡。

單筆規則的 JSON 匯出也可使用。

- 匯出包含完整回應本文、結構化條件與 SSE 設定，不包含連線密碼、伺服器設定、請求歷史或執行中的場景／標籤狀態。回應本文與標頭可能含敏感資料，請妥善保管檔案。
- 每次匯入都建立**新規則 ID 與本地的新回應**，不會依來源 ID 覆寫既有資料。同一檔案中共用回應的規則，會共用一份新複製的回應。重複匯入同一檔案會再新增一批。
- 建立／修改時間與操作人員改由本環境設定，捨棄來源的建立時間與延長紀錄；保留期限從匯入時起，依**目的環境**的規則／回應保留天數重新計算。保護狀態保留，因此受保護規則仍不會被自動清理。
- 保留來源的啟用／停用狀態。啟用規則在交易完成後立即參與比對，仍受目的環境的場景／標籤設定影響。相同路徑、優先序及較新的建立時間可能改變命中結果，不能保證不同環境有完全相同的路由與比對結果。
- 勾選的規則仍在使用的每個來源連線，都需要選擇目的連線。只有在不會混淆時才預先選好建議：原本用 `X-Original-Host` 的沿用它、原本用來源預設連線的對應本環境預設、或本環境恰好有一個同名連線。每個選項仍需你確認，伺服器不會自行依來源 ID 或名稱決定連線。本地既有連線、預設值與憑證不會被修改；請事先建立所需連線。選擇「本環境預設連線」後，未來會跟隨預設連線的變更；若 HTTP 規則已覆寫 `X-Original-Host`，可保留規則指定的主機，或改用本環境的連線。
- JMS 同時存在已啟用的 YAML 目標與資料庫預設連線時，依既有執行語意優先使用 YAML；若要使用資料庫連線，請明確選取該連線。
- 預覽不寫入資料，也不執行連線測試。確認時會重新驗證選項；選取的連線或預設值已變更時，需重新預覽。協定停用、回應內容不完整、規則無效或儲存失敗，都會拒絕／回復整批 JSON，不留下半批資料。
- 請核對依環境而異的 HTTP `targetHost`／路徑及 JMS `matchKey`（佇列名稱）；這些值原樣複製，目的環境佇列名稱不同時需調整規則。
- 獨立環境需使用不同資料庫或 schema，以及獨立的 JMS 收件佇列／broker。共用資料庫的實例會共用匯入結果；共用 broker 同一佇列的消費者會競爭訊息。匯出匯入仍會消耗資料庫與程式資源，不代表完全沒有負載。

舊版僅含 `responseId`、缺少回應本文的匯出檔會被拒絕，請從更新後的來源重新匯出，
不要手動補上 `exportVersion` 繞過檢查。若確認時網路中斷、收不到結果，請先核對目的環境的規則清單；
交易可能已完成，再次匯入會重複新增。

這個搬移流程使用 JSON 完整來回保存規則。Excel 與 OpenAPI 是依各自格式建立規則，
不能當成既有規則或環境設定的完整備份。
兩者也走同一個檢查步驟：先解析檔案、不寫入任何資料，確認後以單一交易建立勾選的規則，失敗時不會留下半批。

## 條件匹配語法

### HTTP Body 條件 (JSON)

| 語法 | 說明 | 範例 |
|------|------|------|
| `field=value` | 簡單欄位 | `userId=123` |
| `a.b.c=value` | 巢狀欄位 | `order.customer.id=VIP001` |
| `arr[0].field=value` | 陣列索引 | `items[0].sku=A001` |

### HTTP Query 條件

| 語法 | 說明 | 匹配請求 |
|------|------|---------|
| `status=active` | Query 參數 | `?status=active` |
| `id=123` | Query 參數 | `?id=123&other=x` |

### JMS Body 條件 (XML)

| 語法 | 說明 |
|------|------|
| `element=value` | 簡單元素 (自動轉 `//element`) |
| `//CustomerId=K123` | XPath 任意位置 |
| `/root/order/id=123` | XPath 絕對路徑 |
| `order/id=123` | 相對路徑：父元素是 `order` 的任何 `id` |
| `//item/@sku=A1` | 屬性值 |

這類簡單路徑以元素與屬性的 **local name** 比對，所以 `CustomerId` 也會符合 `<ns:CustomerId>`；`==` 視為 `=`。HTTP 與 JMS、以及進階條件的 `xpath` selector 都用同一套規則；條件都是簡單路徑時，XML body 只串流掃描一次、不建立 DOM。含 predicate、函式、萬用字元或帶前綴名稱的路徑（例如 `//item[1]`、`//ns:item`）照常使用 XPath。

### 多條件

多條件用分號 `;` 分隔，全部符合才匹配 (AND 邏輯)：
- Body: `custId=K123;type=vip`
- Query: `status=active;page=1`
- Header: `X-Api-Key=abc123;Content-Type*=json`

### HTTP Header 條件

| 語法 | 說明 | 範例 |
|------|------|------|
| `Header=value` | 精確匹配（不區分大小寫） | `X-Api-Key=abc123` |
| `Header!=value` | 不等於 | `Accept!=text/xml` |
| `Header*=value` | 包含 | `Content-Type*=json` |
| `Header~=regex` | 正則匹配 | `Authorization~=Bearer.*` |

### 進階條件（`matchSpec`）

`;` 串接的「而且」條件不夠用時，規則可以在 `matchSpec` 寫結構化條件（REST API、JSON 匯入匯出，
或 `echo.mock/v2` 文件的 `spec.match`）。支援 `all`／`any`／`not` 組合，以及運算子：`equals`、`notEquals`、
`contains`、`matches`、`exists`、`absent`、`gt`／`gte`／`lt`／`lte`（數值）、`in`、`equalToJson`。

```json
{
  "protocol": "HTTP", "matchKey": "/orders", "method": "POST", "responseBody": "{\"tier\":\"gold\"}",
  "matchSpec": {"all": [
    {"source": "header", "name": "X-Tenant", "op": "equals", "value": "acme"},
    {"any": [
      {"source": "body", "selector": {"jsonPath": "$.amount"}, "op": "gte", "value": 1000},
      {"source": "query", "name": "vip", "op": "exists"}
    ]},
    {"not": {"source": "body", "selector": {"jsonPath": "$.status"}, "op": "equals", "value": "CANCELLED"}}
  ]}
}
```

- 取值來源：HTTP 規則可用 `body`、`query`、`header`；JMS 規則可用 `body`（selector：`jsonPath`、`xpath`、`field`、`raw`）。
- 條件不合法時，儲存就會被拒絕並指出位置（例如 `$.all[1].any[0].op`）。上限：64 KiB、16 層、256 個節點、`in` 最多 1,000 個值。
- `matchSpec` 與 `bodyCondition`／`queryCondition`／`headerCondition` 互斥；只由 `{"legacy": {"source": ..., "condition": ...}}`
  片段組成的 `all` 會存成舊欄位。
- 規則編輯畫面的條件區可以從「簡易」切到「進階」，用群組、NOT 與新運算子組合條件；原本的簡易條件會變成舊格式片段，
  比對方式完全不變。只剩舊格式片段時可以直接切回簡易模式，否則會先確認是否清除進階條件。編輯時會即時向後端檢查，並指出出錯的位置。
- 請求中沒有 `matchSpec` 也沒有舊版條件時會保留規則原本的結構化條件（避免舊的呼叫端誤刪）；要清除請送 `{"all": []}`。

## 狀態機場景（Stateful Scenarios）

規則可透過 `scenarioName` 加入指定狀態機，只在 `requiredScenarioState`
符合時命中，並在命中後切換至 `newScenarioState`。每個 Scenario 的初始狀態都是
`Started`。

```json
{
  "protocol": "HTTP",
  "matchKey": "/orders/123/pay",
  "method": "POST",
  "scenarioName": "order-flow",
  "requiredScenarioState": "Started",
  "newScenarioState": "Paid",
  "responseBody": "{\"result\":\"payment-ok\"}"
}
```

使用 `PUT /api/admin/scenarios/{name}/reset` 重置單一 Scenario，或使用
`PUT /api/admin/scenarios/reset` 重置全部 Scenario。

## 動態回應模板

WireMock 風格的 Handlebars 模板引擎，在回應內容中使用 `{{...}}` 語法產生動態內容。

### 基礎語法

```handlebars
{{request.path}}                              // 請求路徑
{{request.method}}                            // HTTP 方法
{{request.query.xxx}}                         // Query 參數
{{request.headers.xxx}}                       // Header 值
{{{request.body}}}                            // 請求 Body
{{now format='yyyy-MM-dd'}}                   // 格式化時間
{{randomValue type='UUID'}}                   // 隨機 UUID
{{randomValue length=8 type='ALPHANUMERIC'}}  // 隨機字串
```

### 條件與迴圈

```handlebars
{{#if (eq request.method 'POST')}}Created{{else}}Other{{/if}}
{{#each (split request.query.ids ',')}}{{this}}{{/each}}
```

比較運算子：`eq`, `ne`, `gt`, `lt`, `contains`, `matches`

### JSONPath / XPath

```handlebars
{{jsonPath request.body '$.user.name'}}
{{xPath request.body '//name/text()'}}
```

### HTTP 與 JMS

各協定共用同一套模板：HTTP 回應、SSE 事件與 JMS 回覆都能使用。內容沒有 `{{` 時原樣回傳，不增加任何成本。

| 變數 | HTTP | JMS |
|------|------|-----|
| `request.body` | 請求內容 | 訊息內容 |
| `request.headers.xxx` | 請求標頭 | `JMSMessageID`、`JMSCorrelationID`、`JMSType`、`JMSDestination`（監聽的 queue）與訊息上的自訂屬性 |
| `request.path` | 請求路徑 | queue，有端點欄位值時一併附上（`ECHO.REQUEST \| Order`） |
| `request.method`、`request.query.xxx` | 方法、query 參數 | 空值 |

```handlebars
<reply><orderId>{{xPath request.body '//orderId/text()'}}</orderId><ref>{{request.headers.JMSCorrelationID}}</ref></reply>
```
