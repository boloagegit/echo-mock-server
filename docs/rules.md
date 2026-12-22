# Rules and Matching

[← Documentation index](README.md)

How a request finds its rule, the condition syntax, stateful scenarios and response templates.

## HTTP Paths

| matchKey | Matches | Does not match |
|----------|---------|----------------|
| `/users/me` | `/users/me` only | everything else |
| `/users/{id}/orders` | `/users/123/orders`, `/users/abc/orders` | `/users/123`, `/users/1/2/orders` |
| `/files/{name}.json` | `/files/report.json` | `/files/report.xml` |
| `/users/*` | everything below `/users/`, at any depth | `/users` |
| `/users/{id}/*` | everything below `/users/123/` | `/users/123` |
| `*` | every path | |

`{name}` stands for one or more characters other than `/`. The name can contain letters, digits, `_`, `-`
and `.`; it is only a label. Anything else in braces is plain text. The query string is not part of the
comparison, and percent-encoded characters are compared as sent.

### Rules created before path variables existed

In earlier versions braces were plain text, so a rule with `/users/{id}` never matched a normal request.
Those rules stay that way after an upgrade: turn on **{ } is any value** beside the path in the rule editor
(or set `"pathTemplate": true` through the API) to make them match any value. New rules have it on. An API
update that omits `pathTemplate` and keeps the path also keeps the stored setting, and JSON files exported
by an earlier version import as plain text.

## Rule Matching Priority

When multiple rules match the same request, the system selects based on the following order:

### Sorting Priority (higher number = higher priority)

1. **matchKey specificity** – Exact paths take priority over wildcard `*`
2. **priority field** – Higher number = higher priority (default 0)
3. **Path variables** (HTTP) – At the same priority, `/users/{id}` comes after `/users/me` and before `/users/*`; fewer variables come first
4. **targetHost specificity** (HTTP) – Specified host takes priority over empty value
5. **Creation time** – Newer rules take priority. This also decides between `/users/me` and `/users/*`: give the exact path a higher priority if it was created first

### Matching Logic

1. **Has conditions and matches** → Return immediately
2. **No conditions** → Record as fallback, take the first one after sorting
3. Finally return the fallback rule or null

### Example

| Rule | targetHost | matchKey | priority | Condition | Order |
|------|------------|----------|----------|-----------|-------|
| A | api.com | /users | 10 | type=vip | 1 |
| B | api.com | /users | 10 | (none) | 2 |
| C | (empty) | /users | 10 | (none) | 3 |
| D | api.com | * | 10 | (none) | 4 |
| E | api.com | /users | 1 | (none) | 5 |

- Request body contains `type=vip` → Matches A
- Request body does not contain `type=vip` → Matches B

Rules with disabled tags do not participate in matching.

## Tag-Based Organization

Tags are used to organize rules by version, feature, or environment:

- **JSON format** – e.g., `{"env":"prod","team":"payment"}`
- **Batch control** – Enable/disable rules by tag (`PUT /api/admin/rules/tag/{key}/{value}/enable|disable`)
- **Quick filter** – Filter rules by tag on the rules page, with group view toggle

## Mock Rule Configuration

### HTTP Rule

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

### Override X-Original-Host on an HTTP rule

In the HTTP rule editor, choose **Forward downstream**, select **X-Original-Host**, and enter a host
or `host:port` in **Override X-Original-Host**. After the rule matches, Echo uses that host even if the
request supplies a different header value. With the field blank, the request header supplies the
destination. The deployment's [X-Original-Host policy](install.md#restricting-x-original-host-targets)
applies to the resolved host.

### Advanced HTTP forwarding overrides (`forwardOverrides`)

All HTTP forwarding modes (`ORIGINAL_HOST`, `DEFAULT_CONNECTION`, and `CONNECTION`) also support
optional request overrides under **Advanced Settings** (or `spec.forwardOverrides` in Rule Apply):

- `path`: replace the outbound request path (must start with `/`, no query/fragment/`..`).
- `setHeaders` / `removeHeaders`: add, replace, or remove outbound request headers (transport-critical headers such as `Host`, `Content-Length`, `Transfer-Encoding`, `Connection`, and `X-Original-Host` cannot be overridden).
- `setQuery` / `removeQuery`: add, replace, or remove outbound query parameters.

### JMS Rule

```json
{
  "protocol": "JMS",
  "matchKey": "ORDER.QUEUE",
  "bodyCondition": "//OrderType=VIP",
  "responseBody": "<response><status>OK</status></response>",
  "delayMs": 50
}
```

For JMS rules, `matchKey` is the queue name. `status` is the HTTP status code of the reply.

## Move rules between environments (JSON)

Enable `ECHO_BULK_IMPORT_EXPORT_ENABLED=true` on both servers and sign in as an ADMIN, or as an account an
ADMIN granted **Import / export** on the Account Management page; the data menu is hidden for other users,
and every bulk import/export endpoint returns 403 for them.

On the source **Rules** page, open the data menu and choose **Export rules…**. Pick the scope:
every rule, the current filter result, or the rules checked with **Batch select**. In the search
box, words separated by spaces must all match and `|` separates alternatives: `payment | order | crm`
finds rules containing any of the three, and `payment uat | crm` finds rules containing both
`payment` and `uat`, or `crm`. Enable each
protocol whose stored rules you want to export on the source.

On the destination, choose **Import rules…**. The dialog keeps one size through three steps:

1. **Choose file** — JSON, Excel or OpenAPI. Nothing is written yet. JSON files up to 32 MB and Excel/OpenAPI files up to 10 MB are accepted by default, enough for a
   typical 2000-rule file; see [Import size limits](install.md#import-size-limits).
2. **Review rules** — every rule in the file is listed with its row number. Rules whose protocol,
   host, method, path and conditions match an existing rule are flagged and start unchecked;
   checking one creates another copy, it never overwrites. Rules that cannot be imported are
   flagged with the reason; uncheck them or fix the file. Only checked rules are imported.
3. **Map connections** — shown only when a checked rule forwards. Each source connection lists its
   name, source ID and the rules that use it. Choose where those rules forward to here.

The single-rule JSON export is also accepted.

- Exports include complete response bodies, structured conditions and SSE settings. They do not include connection credentials, server configuration, request history or runtime scenario/tag state. Treat the file as application data; response bodies and headers can contain secrets.
- Every import creates **new rule IDs and new local responses**. Existing rules and responses are never overwritten by source IDs. Rules sharing a response in one file share a newly copied response in the destination. Importing the same file again creates another set of copies.
- Creation/update times and authors are set locally. Old creation and extension times are discarded; retention starts at import time using the **destination's** rule/response retention settings. The protected flag is preserved, so protected rules remain exempt from automatic rule cleanup.
- Enabled/disabled flags are preserved. Enabled imports participate in matching after the transaction commits, subject to the destination's scenario/tag settings. Overlapping paths, priorities and the newer creation time can change which rule matches; importing does not guarantee identical routing or matching in a different environment.
- Forwarding rules need a destination connection for every source connection still used by a checked rule. The dialog preselects a suggestion only when it is unambiguous: `X-Original-Host` for rules that used it, this environment's default for rules that used the source default, or the one local connection with the same name. You still confirm each choice, and the server never resolves a connection from a source ID or name on its own. Existing profiles, defaults and credentials remain unchanged. Configure destination profiles beforehand; choosing its default connection follows future changes to that default. For HTTP rules with an override, the mapping can keep the host saved in the rule or select a local connection.
- For JMS defaults, an enabled YAML target takes precedence over a database default, matching runtime forwarding. Select the database profile explicitly to use it instead.
- Preview performs no writes or connection tests. Confirmation revalidates destination choices; if a selected profile/default has changed, preview again. Invalid/disabled protocols, incomplete response data or a save failure reject/roll back the entire JSON batch.
- Review environment-dependent fields such as HTTP `targetHost`/paths and JMS `matchKey` (queue name); these are copied literally. Different destination queue names require rule changes.
- Use separate databases/schemas and separate JMS source queues/brokers for independent environments. Instances sharing a database share imported data; consumers sharing a broker queue compete for its messages. Export/import uses database and application resources; it is not a zero-load operation.

Old metadata-only exports that contain a `responseId` without the response body are rejected;
re-export them from the updated source. Do not add `exportVersion` by hand to bypass this check.
If the confirmation reply is lost, check the destination rule list before retrying: the transaction
may already have committed, and another import creates new copies.

JSON is the round-trip format for this workflow. Excel and OpenAPI imports create rules from their
own formats; they are not complete backups of existing rules or environment configuration.
They go through the same review: the file is parsed without writing anything, and the checked
rules are created in one transaction, so a failure leaves no partial batch.

## Condition Matching Syntax

### HTTP Body Conditions (JSON)

| Syntax | Description | Example |
|--------|-------------|---------|
| `field=value` | Simple field | `userId=123` |
| `a.b.c=value` | Nested field | `order.customer.id=VIP001` |
| `arr[0].field=value` | Array index | `items[0].sku=A001` |

### HTTP Query Conditions

| Syntax | Description | Matches |
|--------|-------------|---------|
| `status=active` | Query parameter | `?status=active` |
| `id=123` | Query parameter | `?id=123&other=x` |

### JMS Body Conditions (XML)

| Syntax | Description |
|--------|-------------|
| `element=value` | Simple element (auto-converts to `//element`) |
| `//CustomerId=K123` | XPath anywhere |
| `/root/order/id=123` | XPath absolute path |
| `order/id=123` | Relative path: any `id` whose parent is `order` |
| `//item/@sku=A1` | Attribute value |

Simple paths like these match element and attribute **local names**, so `CustomerId` also matches `<ns:CustomerId>`; `==` is treated as `=`. The same rules apply to HTTP and JMS and to `xpath` selectors in advanced conditions, and XML bodies whose conditions only use simple paths are scanned once without building a DOM. Paths with predicates, functions, wildcards or prefixed names (for example `//item[1]`, `//ns:item`) use XPath.

### Multiple Conditions

Multiple conditions separated by `;` must all match (AND logic):
- Body: `custId=K123;type=vip`
- Query: `status=active;page=1`
- Header: `X-Api-Key=abc123;Content-Type*=json`

### HTTP Header Conditions

| Syntax | Description | Example |
|--------|-------------|---------|
| `Header=value` | Exact match (case-insensitive) | `X-Api-Key=abc123` |
| `Header!=value` | Not equal | `Accept!=text/xml` |
| `Header*=value` | Contains | `Content-Type*=json` |
| `Header~=regex` | Regex match | `Authorization~=Bearer.*` |

### Advanced Conditions (`matchSpec`)

When `;`-joined AND conditions are not enough, a rule can carry a structured condition tree in
`matchSpec` (REST API, JSON import/export, or `echo.mock/v2` documents as `spec.match`). It supports
`all` / `any` / `not` groups and these operators: `equals`, `notEquals`, `contains`, `matches`,
`exists`, `absent`, `gt` / `gte` / `lt` / `lte` (numeric), `in`, and `equalToJson`.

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

- Sources: HTTP rules use `body`, `query` and `header`; JMS rules use `body` (selectors `jsonPath`, `xpath`, `field`, `raw`).
- Invalid trees are rejected on save with the JSON path of the problem (for example `$.all[1].any[0].op`).
  Limits: 64 KiB, 16 levels, 256 nodes, 1,000 `in` values.
- `matchSpec` and `bodyCondition` / `queryCondition` / `headerCondition` are mutually exclusive. A tree that is only
  an `all` of `{"legacy": {"source": ..., "condition": ...}}` fragments is stored as the legacy fields.
- In the rule editor, switch the condition block from **Simple** to **Advanced** to build groups, NOT and the new
  operators; existing simple conditions become legacy fragments that keep their exact matching. Switching back is
  instant when only legacy fragments remain, otherwise the editor asks before clearing the advanced conditions.
  The editor checks the tree against the server while you type and points at the failing node.
- A request that omits both `matchSpec` and legacy conditions keeps a rule's structured conditions (so older clients
  cannot erase them by accident); send `{"all": []}` to clear them.

## Stateful Scenarios

Rules can participate in a named state machine using `scenarioName`, match only in
`requiredScenarioState`, and transition to `newScenarioState` after a successful match.
Every scenario starts in `Started`.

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

Reset one scenario with `PUT /api/admin/scenarios/{name}/reset`, or all scenarios
with `PUT /api/admin/scenarios/reset`.

## Dynamic Response Templates

WireMock-style Handlebars template engine. Use `{{...}}` syntax in response content to generate dynamic content.

### Basic Syntax

```handlebars
{{request.path}}                              // Request path
{{request.method}}                            // HTTP method
{{request.query.xxx}}                         // Query parameter
{{request.headers.xxx}}                       // Header value
{{{request.body}}}                            // Request body
{{now format='yyyy-MM-dd'}}                   // Formatted time
{{randomValue type='UUID'}}                   // Random UUID
{{randomValue length=8 type='ALPHANUMERIC'}}  // Random string
```

### Conditions & Loops

```handlebars
{{#if (eq request.method 'POST')}}Created{{else}}Other{{/if}}
{{#each (split request.query.ids ',')}}{{this}}{{/each}}
```

Comparison operators: `eq`, `ne`, `gt`, `lt`, `contains`, `matches`

### JSONPath / XPath

```handlebars
{{jsonPath request.body '$.user.name'}}
{{xPath request.body '//name/text()'}}
```

### HTTP and JMS

Templates work the same way for every protocol: HTTP responses, SSE events and JMS replies. Content without `{{` is returned unchanged at no extra cost.

| Variable | HTTP | JMS |
|----------|------|-----|
| `request.body` | Request body | Message text |
| `request.headers.xxx` | Request header | `JMSMessageID`, `JMSCorrelationID`, `JMSType`, `JMSDestination` (the listening queue) and the message's own properties |
| `request.path` | Request path | Queue, plus the endpoint field value when present (`ECHO.REQUEST \| Order`) |
| `request.method`, `request.query.xxx` | Method, query parameter | Empty |

```handlebars
<reply><orderId>{{xPath request.body '//orderId/text()'}}</orderId><ref>{{request.headers.JMSCorrelationID}}</ref></reply>
```
