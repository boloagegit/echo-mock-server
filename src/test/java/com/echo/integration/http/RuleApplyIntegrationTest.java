package com.echo.integration.http;

import com.echo.dto.RuleApplyDocument;
import com.echo.dto.RuleApplyResult;
import com.echo.dto.RuleDto;
import com.echo.entity.Protocol;
import com.echo.integration.base.BaseIntegrationTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RuleApplyIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void savedRuleHostAppearsInTheManifestAndCanBeCleared() {
        RuleDto rule = RuleDto.builder().protocol(Protocol.HTTP).action("FORWARD")
                .matchKey("/apply/host-override").method("GET").targetHost("incoming.example")
                .forwardOriginalHost(" downstream.example:8443 ").build();
        var created = adminClient().postForEntity("/api/admin/rules", rule, RuleDto.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody().getForwardOriginalHost()).isEqualTo("downstream.example:8443");

        RuleApplyDocument manifest = adminClient().getForObject("/api/admin/rules/{id}/manifest",
                RuleApplyDocument.class, created.getBody().getId());
        assertThat(manifest.getSpec().getTargetHost()).isEqualTo("incoming.example");
        assertThat(manifest.getSpec().getForwardOriginalHost()).isEqualTo("downstream.example:8443");
        manifest.getSpec().setForwardOriginalHost("https://downstream.example/path");
        var invalid = apply(manifest, Map.class);
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalid.getBody()).containsEntry("path", "spec.forwardOriginalHost");

        manifest.getSpec().setForwardOriginalHost(null);
        var updated = apply(manifest, RuleApplyResult.class);
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody().resource().getSpec().getForwardOriginalHost()).isNull();
    }

    @Test
    void savedRuleForwardOverridesAppearInManifestAndValidate() throws Exception {
        var overrides = objectMapper.readTree("""
                {"path":"/v2/orders","setHeaders":{"X-Env":"UAT"},"removeHeaders":["X-Debug"],"setQuery":{"env":"uat"},"removeQuery":["mock"]}
                """);
        RuleDto rule = RuleDto.builder().protocol(Protocol.HTTP).action("FORWARD")
                .matchKey("/apply/forward-overrides").method("GET").targetHost("incoming.example")
                .forwardOverrides(overrides).build();
        var created = adminClient().postForEntity("/api/admin/rules", rule, RuleDto.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody().getForwardOverrides()).isEqualTo(overrides);

        RuleApplyDocument manifest = adminClient().getForObject("/api/admin/rules/{id}/manifest",
                RuleApplyDocument.class, created.getBody().getId());
        assertThat(manifest.getSpec().getForwardOverrides()).isEqualTo(overrides);

        manifest.getSpec().setForwardOverrides(objectMapper.readTree("{\"setHeaders\":{\"Host\":\"evil.example\"}}"));
        var invalid = apply(manifest, Map.class);
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalid.getBody()).containsEntry("path", "spec.forwardOverrides");

        manifest.getSpec().setForwardOverrides(null);
        var updated = apply(manifest, RuleApplyResult.class);
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody().resource().getSpec().getForwardOverrides()).isNull();
    }

    @Test
    @DisplayName("Applying HTTP JSON creates and returns a reusable canonical resource")
    void applyHttpRuleCreatesThenUpdatesWithResourceVersion() throws Exception {
        RuleApplyDocument create = httpDocument("/apply/orders", "POST", "initial");

        ResponseEntity<RuleApplyResult> created = apply(create, RuleApplyResult.class);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        RuleApplyResult createdResult = created.getBody();
        assertThat(createdResult).isNotNull();
        assertThat(createdResult.operation()).isEqualTo("CREATED");
        RuleApplyDocument canonical = createdResult.resource();
        assertThat(canonical.getMetadata().getId()).isNotBlank();
        assertThat(canonical.getMetadata().getResourceVersion()).isNotNull();
        assertThat(canonical.getSpec().getResponseBody())
                .isEqualTo(objectMapper.readTree("{\"message\":\"initial\"}"));

        canonical.getSpec().setDescription("updated through apply");
        canonical.getSpec().setResponseBody(objectMapper.readTree("{\"message\":\"updated\"}"));
        ResponseEntity<RuleApplyResult> updated = apply(canonical, RuleApplyResult.class);

        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody()).isNotNull();
        assertThat(updated.getBody().operation()).isEqualTo("UPDATED");
        assertThat(updated.getBody().resource().getMetadata().getId())
                .isEqualTo(canonical.getMetadata().getId());
        assertThat(updated.getBody().resource().getMetadata().getResourceVersion())
                .isGreaterThan(canonical.getMetadata().getResourceVersion());
        assertThat(updated.getBody().resource().getSpec().getDescription())
                .isEqualTo("updated through apply");
    }

    @Test
    @DisplayName("Rule creation rejects client-supplied IDs and requires server-generated IDs")
    void createRejectsClientSuppliedId() throws Exception {
        RuleApplyDocument document = httpDocument("/apply/client-id", "GET", "value");
        document.setMetadata(RuleApplyDocument.Metadata.builder()
                .id("997a9b59-e57a-4777-9522-580cf38a5422")
                .build());

        ResponseEntity<Map> response = adminClient().exchange(
                "/api/admin/rules/apply",
                HttpMethod.POST,
                new HttpEntity<>(document),
                Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("validationCode", "SYSTEM_FIELD_READ_ONLY");
        assertThat(response.getBody()).containsEntry("path", "metadata.id");
    }

    @Test
    @DisplayName("The update endpoint binds the original rule ID and rejects retargeting through JSON")
    void updateRejectsDocumentIdDifferentFromPath() throws Exception {
        RuleApplyDocument first = apply(
                httpDocument("/apply/first", "GET", "first"), RuleApplyResult.class)
                .getBody().resource();
        RuleApplyDocument second = apply(
                httpDocument("/apply/second", "GET", "second"), RuleApplyResult.class)
                .getBody().resource();
        second.getSpec().setDescription("must not overwrite first");

        ResponseEntity<Map> response = adminClient().exchange(
                "/api/admin/rules/{id}/apply",
                HttpMethod.PUT,
                new HttpEntity<>(second),
                Map.class,
                first.getMetadata().getId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("validationCode", "RESOURCE_ID_MISMATCH");
        assertThat(response.getBody()).containsEntry("path", "metadata.id");

        ResponseEntity<RuleApplyDocument> unchanged = adminClient().getForEntity(
                "/api/admin/rules/{id}/manifest",
                RuleApplyDocument.class,
                first.getMetadata().getId());
        assertThat(unchanged.getBody().getSpec().getDescription()).isEqualTo("JSON Apply HTTP");
    }

    @Test
    @DisplayName("Reapplying an identical responseBody reuses the existing Response")
    void exactReapplyReusesResponse() throws Exception {
        ResponseEntity<RuleApplyResult> created = apply(
                httpDocument("/apply/idempotent", "GET", "same"), RuleApplyResult.class);
        RuleApplyDocument canonical = created.getBody().resource();
        Long originalResponseId = canonical.getSpec().getResponseId();

        ResponseEntity<RuleApplyResult> updated = apply(canonical, RuleApplyResult.class);

        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody().resource().getSpec().getResponseId()).isEqualTo(originalResponseId);
    }

    @Test
    @DisplayName("A stale resourceVersion cannot overwrite a newer rule")
    void staleResourceVersionReturnsConflict() throws Exception {
        RuleApplyDocument stale = apply(
                httpDocument("/apply/conflict", "GET", "v1"), RuleApplyResult.class)
                .getBody().resource();
        RuleApplyDocument current = objectMapper.readValue(
                objectMapper.writeValueAsString(stale), RuleApplyDocument.class);
        current.getSpec().setDescription("first update");
        apply(current, RuleApplyResult.class);

        stale.getSpec().setDescription("stale update");
        ResponseEntity<Map> response = apply(stale, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsEntry("error", "RESOURCE_VERSION_CONFLICT");
    }

    @Test
    @DisplayName("Apply can create JMS rules")
    void applyCreatesJmsRule() throws Exception {
        RuleApplyDocument document = RuleApplyDocument.builder()
                .apiVersion(RuleApplyDocument.API_VERSION)
                .kind(RuleApplyDocument.KIND)
                .spec(RuleApplyDocument.Spec.builder()
                        .protocol(Protocol.JMS)
                        .matchKey("ORDER.APPLY.Q")
                        .description("JSON Apply JMS")
                        .enabled(true)
                        .protectedRule(false)
                        .priority(10)
                        .responseBody(objectMapper.getNodeFactory().textNode("accepted"))
                        .delayMs(0L)
                        .build())
                .build();

        ResponseEntity<RuleApplyResult> response = apply(document, RuleApplyResult.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody().resource().getSpec().getProtocol()).isEqualTo(Protocol.JMS);
        assertThat(response.getBody().resource().getSpec().getMatchKey()).isEqualTo("ORDER.APPLY.Q");
        assertThat(response.getBody().resource().getSpec().getResponseBody().textValue()).isEqualTo("accepted");
    }

    @Test
    @DisplayName("Apply fails fast on missing required fields")
    void missingMatchKeyReturnsBadRequest() {
        RuleApplyDocument invalid = RuleApplyDocument.builder()
                .apiVersion(RuleApplyDocument.API_VERSION)
                .kind(RuleApplyDocument.KIND)
                .spec(RuleApplyDocument.Spec.builder()
                        .protocol(Protocol.HTTP)
                        .method("GET")
                        .build())
                .build();

        ResponseEntity<Map> response = apply(invalid, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("error", "spec.matchKey is required");
    }

    @Test
    @DisplayName("Apply rejects misspelled fields instead of silently ignoring them")
    void unknownSpecFieldReturnsBadRequest() throws Exception {
        String json = """
                {
                  "apiVersion": "echo.mock/v1",
                  "kind": "Rule",
                  "spec": {
                    "protocol": "HTTP",
                    "method": "GET",
                    "matchKey": "/apply/typo",
                    "delayMS": 500
                  }
                }
                """;

        ResponseEntity<Map> response = adminClient().postForEntity(
                "/api/admin/rules/apply", new HttpEntity<>(json, jsonHeaders()), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("error", "Unknown spec field: delayMS");
        assertThat(response.getBody()).containsEntry("validationCode", "UNKNOWN_FIELD");
        assertThat(response.getBody()).containsEntry("path", "spec.delayMS");
    }

    @Test
    @DisplayName("The declarative schema documents allowed values and protocol applicability")
    void schemaDescribesAllowedValuesAndApplicability() {
        ResponseEntity<Map> response = adminClient().getForEntity("/api/admin/rules/schema", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("apiVersion", RuleApplyDocument.API_VERSION);
        assertThat((java.util.List<?>) response.getBody().get("fields")).isNotEmpty();
    }

    @Test
    @DisplayName("JMS documents reject HTTP-only fields")
    void jmsDocumentRejectsHttpOnlyFieldWithStructuredError() throws Exception {
        String json = """
                {
                  "apiVersion": "echo.mock/v1",
                  "kind": "Rule",
                  "spec": {
                    "protocol": "JMS",
                    "matchKey": "ORDER.Q",
                    "status": 200,
                    "responseBody": "ok"
                  }
                }
                """;

        ResponseEntity<Map> response = adminClient().postForEntity(
                "/api/admin/rules/apply", new HttpEntity<>(json, jsonHeaders()), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("validationCode", "NOT_APPLICABLE");
        assertThat(response.getBody()).containsEntry("path", "spec.status");
    }

    @Test
    @DisplayName("Apply cannot change an existing rule's protocol")
    void protocolChangeReturnsConflict() throws Exception {
        RuleApplyDocument canonical = apply(
                httpDocument("/apply/protocol", "GET", "http"), RuleApplyResult.class)
                .getBody().resource();
        canonical.getSpec().setProtocol(Protocol.JMS);
        canonical.getSpec().setMethod(null);
        canonical.getSpec().setTargetHost(null);
        canonical.getSpec().setQueryCondition(null);
        canonical.getSpec().setHeaderCondition(null);
        canonical.getSpec().setStatus(null);
        canonical.getSpec().setResponseHeaders(null);
        canonical.getSpec().setSseEnabled(null);
        canonical.getSpec().setSseLoopEnabled(null);
        canonical.getSpec().setResponseContentType(null);
        canonical.getSpec().setAction(null);
        canonical.getSpec().setForwardTargetMode(null);
        canonical.getSpec().setHttpTargetConnectionId(null);

        ResponseEntity<Map> response = apply(canonical, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).containsEntry("error", "PROTOCOL_IMMUTABLE");
    }

    private RuleApplyDocument httpDocument(String path, String method, String message) throws Exception {
        return RuleApplyDocument.builder()
                .apiVersion(RuleApplyDocument.API_VERSION)
                .kind(RuleApplyDocument.KIND)
                .spec(RuleApplyDocument.Spec.builder()
                        .protocol(Protocol.HTTP)
                        .matchKey(path)
                        .method(method)
                        .description("JSON Apply HTTP")
                        .enabled(true)
                        .protectedRule(false)
                        .priority(0)
                        .status(200)
                        .responseHeaders(Map.of("Content-Type", "application/json"))
                        .responseBody(objectMapper.readTree("{\"message\":\"" + message + "\"}"))
                        .delayMs(0L)
                        .action("MOCK")
                        .build())
                .build();
    }

    private <T> ResponseEntity<T> apply(RuleApplyDocument document, Class<T> responseType) {
        String id = document.getMetadata() == null ? null : document.getMetadata().getId();
        if (id != null && !id.isBlank()) {
            return adminClient().exchange(
                    "/api/admin/rules/{id}/apply",
                    HttpMethod.PUT,
                    new HttpEntity<>(document),
                    responseType,
                    id);
        }
        return adminClient().exchange(
                "/api/admin/rules/apply",
                HttpMethod.POST,
                new HttpEntity<>(document),
                responseType);
    }

    private org.springframework.http.HttpHeaders jsonHeaders() {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        headers.setAccept(java.util.List.of(org.springframework.http.MediaType.APPLICATION_JSON));
        return headers;
    }
}
