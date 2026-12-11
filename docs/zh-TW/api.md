# REST API

[← 文件目錄](README.md)

網頁管理介面背後的主要 API。ADMIN 表示只有管理員可用。

**權限。** 寫入（POST、PUT、DELETE）需要登入，例外是登入本身（`/api/auth/**`），以及帳號申請的 `POST /api/admin/builtin-users/forgot-password` 與 `POST /api/admin/builtin-users/register`。預設有一些唯讀 GET 不用登入：
- `/api/admin/status`
- 規則查詢：`/api/admin/rules/{id}`、`/rules/page`、`/rules/groups`、`/rules/group`、`/rules/import-template`、`/rules/{id}/audit`、`/rules/{id}/order`（`/rules/export` 仍限 ADMIN）
- `/api/admin/audit`
- `/api/admin/responses/{id}`、`/responses/{id}/rules`、`/responses/summary`

一次取回全部的 `GET /api/admin/rules`、`GET /api/admin/responses`，以及請求紀錄，都需要登入。實際以 `src/main/java/com/echo/config/SecurityConfig.java` 為準。

**範圍。** 這裡沒有列出全部路徑。管理介面還會用到宣告式規則、狀態機場景、規則順序分析、HTTP 與 JMS 目標連線、資源監控與請求紀錄詳情等 API。

## 規則管理

| Method | Path | 說明 |
|--------|------|------|
| GET | /api/admin/rules | 列出所有規則 |
| GET | /api/admin/rules/{id} | 取得規則（含回應 body） |
| POST | /api/admin/rules | 建立規則 |
| PUT | /api/admin/rules/{id} | 更新規則 |
| DELETE | /api/admin/rules/{id} | 刪除規則 |
| POST | /api/admin/rules/{id}/test | 測試規則匹配 |
| PUT | /api/admin/rules/{id}/enable | 啟用規則 |
| PUT | /api/admin/rules/{id}/disable | 停用規則 |
| PUT | /api/admin/rules/{id}/protect | 保護規則 |
| PUT | /api/admin/rules/{id}/unprotect | 取消保護 |
| PUT | /api/admin/rules/{id}/extend | 展延規則 |
| PUT | /api/admin/rules/batch/enable | 批次啟用 |
| PUT | /api/admin/rules/batch/disable | 批次停用 |
| PUT | /api/admin/rules/batch/protect | 批次保護 |
| PUT | /api/admin/rules/batch/unprotect | 批次取消保護 |
| PUT | /api/admin/rules/batch/extend | 批次展延 |
| PUT | /api/admin/rules/tag/{key}/{value}/enable | 依標籤啟用 (ADMIN) |
| PUT | /api/admin/rules/tag/{key}/{value}/disable | 依標籤停用 (ADMIN) |
| GET | /api/admin/rules/export | 匯出規則 (ADMIN)。不帶參數時匯出全部；帶清單篩選參數 `protocol`、`enabled`、`isProtected`、`mode`、`expiring`、`unreachable`、`keyword` 時只匯出篩選結果（`keyword` 以空白分隔需全部符合，`|` 分隔「或」） |
| POST | /api/admin/rules/export | 匯出 `{"ids": [...]}` 指定的規則 (ADMIN) |
| GET | /api/admin/rules/{id}/json | 匯出單筆規則 |
| POST | /api/admin/rules/import | 匯入單筆規則 (ADMIN) |
| POST | /api/admin/rules/import-batch | 批次匯入 (ADMIN) |
| POST | /api/admin/rules/import/preview | 預覽可攜 JSON 規則：逐列摘要（`rows`，與現有規則相同時 `duplicate` 為 true）、帶代碼的問題清單，以及目的連線選項與建議值 `suggestion`（ADMIN，不寫入） |
| POST | /api/admin/rules/import/confirm | 以明確的連線對應在單一交易中建立新規則與回應；`excludedRows` 依列號略過 (ADMIN) |
| POST | /api/admin/rules/import-excel/parse | 將 Excel 解析為可攜規則，不寫入任何資料 (ADMIN) |
| POST | /api/admin/rules/import-excel | Excel 匯入，單一交易 (ADMIN) |
| POST | /api/admin/rules/import-openapi/preview | 將 OpenAPI 3.x / Swagger 2.x 解析為可攜規則（ADMIN，不寫入） |
| POST | /api/admin/rules/import-openapi/confirm | 以單一交易建立解析出的 OpenAPI 規則 (ADMIN) |
| GET | /api/admin/rules/import-template | 下載 Excel 匯入範本 |
| DELETE | /api/admin/rules/batch | 批次刪除 (ADMIN) |
| DELETE | /api/admin/rules/all | 全部刪除 (ADMIN) |

## 回應管理

| Method | Path | 說明 |
|--------|------|------|
| GET | /api/admin/responses | 列出回應（支援 keyword 搜尋） |
| GET | /api/admin/responses/summary | 回應摘要（含使用數） |
| GET | /api/admin/responses/{id} | 取得回應 |
| GET | /api/admin/responses/{id}/rules | 使用此回應的規則 |
| POST | /api/admin/responses | 建立回應 |
| PUT | /api/admin/responses/{id} | 更新回應 |
| DELETE | /api/admin/responses/{id} | 刪除回應（連帶刪除關聯規則） |
| PUT | /api/admin/responses/{id}/extend | 展延回應 |
| PUT | /api/admin/responses/batch/extend | 批次展延回應 |
| GET | /api/admin/responses/orphan-count | 孤兒回應數量 |
| DELETE | /api/admin/responses/orphans | 刪除孤兒回應 |
| GET | /api/admin/responses/export | 匯出全部回應 (ADMIN) |
| POST | /api/admin/responses/import-batch | 批次匯入回應 (ADMIN) |
| DELETE | /api/admin/responses/batch | 批次刪除回應 (ADMIN) |
| DELETE | /api/admin/responses/all | 全部刪除回應 (ADMIN) |

## 紀錄查詢

| Method | Path | 說明 |
|--------|------|------|
| GET | /api/admin/logs | 請求紀錄（需登入；支援 ruleId/protocol/matched/endpoint 篩選） |
| GET | /api/admin/logs/summary | 請求紀錄摘要（需登入） |
| DELETE | /api/admin/logs/all | 刪除全部請求紀錄 (ADMIN) |
| GET | /api/admin/rules/{id}/audit | 單筆規則修訂紀錄 |
| GET | /api/admin/audit | 修訂紀錄。帶 `page` 時回傳一頁摘要，不含修改前後的完整內容：`keyword` 比對規則或回應 ID、路徑、佇列名稱與說明；`type=RULE\|RESPONSE`；`ruleId` 只看單一規則或回應（回應為 `response-{id}`）；另有 `action`、`operator`、`size`、`sort`、`direction`。每筆摘要附 `targetName`、`targetProtocol` 與「改了什麼」的 `summary`。`detailId={id}` 回傳單筆完整內容 |
| DELETE | /api/admin/audit/all | 刪除全部修訂紀錄 (ADMIN) |

## 系統管理

匿名維運探針：`GET /actuator/health/liveness` 檢查程序存活，`GET /actuator/health/readiness` 另外檢查 DB、磁碟空間與既有 JMS 來源 listener。只回傳 `status`，無法服務時 readiness 回 503。其他 Actuator 路徑仍須登入，見[設定](configuration.md#健康檢查)。

| Method | Path | 說明 |
|--------|------|------|
| GET | /api/admin/status | 系統狀態（含 JVM、DB、統計） |
| GET | /api/admin/backup/status | 備份狀態與檔案列表 |
| POST | /api/admin/backup | 手動觸發備份 |

## 帳號管理

| Method | Path | 說明 |
|--------|------|------|
| GET | /api/admin/builtin-users | 列出內建帳號 (ADMIN) |
| POST | /api/admin/builtin-users | 建立帳號 (ADMIN) |
| PUT | /api/admin/builtin-users/{id}/enable | 啟用帳號 (ADMIN) |
| PUT | /api/admin/builtin-users/{id}/disable | 停用帳號 (ADMIN) |
| DELETE | /api/admin/builtin-users/{id} | 刪除帳號 (ADMIN) |
| POST | /api/admin/builtin-users/{id}/reset-password | 重設密碼 (ADMIN) |
| POST | /api/admin/builtin-users/forgot-password | 忘記密碼（公開） |
| POST | /api/admin/builtin-users/register | 自助註冊（公開，需啟用） |
| PUT | /api/account/change-password | 修改自己的密碼（已登入） |
| GET | /api/admin/account-permissions | 可授權的權限，以及具額外權限的帳號 (ADMIN) |
| PUT | /api/admin/account-permissions/{username}?source=LOCAL\|LDAP | 取代帳號的額外權限，內容 `{"permissions":["BULK_TRANSFER"]}`；空清單代表全部移除。`source` 預設為 `LOCAL` (ADMIN) |
| DELETE | /api/admin/account-permissions/{username}?source=LOCAL\|LDAP | 移除該來源帳號的所有額外權限 (ADMIN) |

匯出、匯入 API 接受 ADMIN 帳號與被授權 `BULK_TRANSFER` 的帳號。`GET /api/admin/status` 會回傳目前帳號的 `canBulkTransfer`。

## 問題回報

需要開啟 `ECHO_ISSUE_REPORTING_ENABLED`，關閉時這些 API 回 404。

| Method | Path | 說明 |
|--------|------|------|
| GET | /api/admin/issues | 列出問題回報（已登入；舊的不分頁 API） |
| GET | /api/admin/issues/page | 分頁查詢；支援 status/keyword/page/size/sort/direction，並回傳全部未結案數 |
| GET | /api/admin/issues/{id} | 取得單筆問題回報 |
| POST | /api/admin/issues | 建立問題回報（已登入） |
| PUT | /api/admin/issues/{id}/reply | 回覆 (ADMIN) |
| PUT | /api/admin/issues/{id}/resolve | 結案 (ADMIN) |
| PUT | /api/admin/issues/{id}/reopen | 重新開啟 (ADMIN) |
| DELETE | /api/admin/issues/{id} | 刪除 (ADMIN) |

## JMS 測試

| Method | Path | 說明 |
|--------|------|------|
| POST | /api/admin/jms/test | 發送測試訊息到 ECHO.REQUEST |
