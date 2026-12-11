package com.echo.integration.security;

import com.echo.integration.base.BaseIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** USER accounts granted BULK_TRANSFER can export and import; nothing else becomes available to them. */
@TestPropertySource(properties = "echo.features.bulk-import-export-enabled=true")
class AccountPermissionIntegrationTest extends BaseIntegrationTest {

    private static final String VENDOR = "vendor-transfer";
    private static final String PASSWORD = "vendor-password-1";
    private static final String PORTABLE = "[{\"exportVersion\":1,\"id\":\"source\",\"protocol\":\"HTTP\","
            + "\"matchKey\":\"/granted-import\",\"method\":\"GET\",\"responseBody\":\"ok\"}]";

    private final ObjectMapper mapper = new ObjectMapper();
    private Long vendorId;

    @BeforeEach
    void createVendor() throws Exception {
        var created = adminClient().postForEntity("/api/admin/builtin-users",
                Map.of("username", VENDOR, "password", PASSWORD), String.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).as(created.getBody()).isTrue();
        vendorId = mapper.readTree(created.getBody()).get("id").asLong();
    }

    @AfterEach
    void deleteVendor() {
        adminClient().exchange("/api/admin/account-permissions/" + VENDOR, HttpMethod.DELETE, null, Void.class);
        if (vendorId != null) {
            adminClient().exchange("/api/admin/builtin-users/" + vendorId, HttpMethod.DELETE, null, String.class);
        }
    }

    @Test
    void withoutAGrantAUserCannotExportOrImport() throws Exception {
        assertThat(vendor().getForEntity("/api/admin/rules/export", String.class).getStatusCode().value()).isEqualTo(403);
        assertThat(preview().getStatusCode().value()).isEqualTo(403);
        assertThat(status().get("canBulkTransfer").asBoolean()).isFalse();
    }

    @Test
    void aGrantAllowsExportAndImportAtOnceAndRevokingRemovesItAtOnce() throws Exception {
        var granted = grant(VENDOR, List.of("BULK_TRANSFER"));
        assertThat(granted.getStatusCode().value()).isEqualTo(200);
        assertThat(granted.getBody()).contains("BULK_TRANSFER").contains("\"grantedBy\":\"admin\"");

        assertThat(status().get("canBulkTransfer").asBoolean()).isTrue();
        assertThat(status().get("isAdmin").asBoolean()).isFalse();
        assertThat(vendor().getForEntity("/api/admin/rules/export", String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(vendor().getForEntity("/api/admin/responses/export", String.class).getStatusCode().value()).isEqualTo(200);
        var preview = preview();
        assertThat(preview.getStatusCode().value()).as(preview.getBody()).isEqualTo(200);
        var confirmed = vendor().exchange("/api/admin/rules/import/confirm", HttpMethod.POST,
                json("{\"rules\":" + PORTABLE + ",\"connectionMappings\":{},\"excludedRows\":[]}"), String.class);
        assertThat(confirmed.getStatusCode().value()).as(confirmed.getBody()).isEqualTo(200);
        assertThat(confirmed.getBody()).contains("\"imported\":1");

        // Still ADMIN only: destructive batch operations and permission management.
        assertThat(vendor().exchange("/api/admin/rules/all", HttpMethod.DELETE, null, String.class)
                .getStatusCode().value()).isEqualTo(403);
        assertThat(vendor().getForEntity("/api/admin/account-permissions", String.class).getStatusCode().value()).isEqualTo(403);
        assertThat(vendor().exchange("/api/admin/account-permissions/" + VENDOR, HttpMethod.PUT,
                json("{\"permissions\":[\"BULK_TRANSFER\"]}"), String.class).getStatusCode().value()).isEqualTo(403);

        assertThat(grant(VENDOR, List.of()).getStatusCode().value()).isEqualTo(200);
        assertThat(vendor().getForEntity("/api/admin/rules/export", String.class).getStatusCode().value()).isEqualTo(403);
        assertThat(status().get("canBulkTransfer").asBoolean()).isFalse();
    }

    @Test
    void aGrantDoesNotApplyToADifferentlyCasedAccount() throws Exception {
        // Built-in user names are case-sensitive, so another account such as a self-registered
        // "Vendor-Transfer" must not inherit the grant of "vendor-transfer".
        assertThat(grant("Vendor-Transfer", List.of("BULK_TRANSFER")).getStatusCode().value()).isEqualTo(200);
        try {
            assertThat(vendor().getForEntity("/api/admin/rules/export", String.class).getStatusCode().value()).isEqualTo(403);
            assertThat(status().get("canBulkTransfer").asBoolean()).isFalse();
        } finally {
            adminClient().exchange("/api/admin/account-permissions/Vendor-Transfer", HttpMethod.DELETE, null, Void.class);
        }
    }

    @Test
    void aGrantDoesNotApplyToAWhitespacePaddedAccount() throws Exception {
        // Built-in user names are stored untrimmed, so " vendor-transfer" is a different account.
        String padded = " " + VENDOR;
        var created = adminClient().postForEntity("/api/admin/builtin-users",
                Map.of("username", padded, "password", PASSWORD), String.class);
        assertThat(created.getStatusCode().is2xxSuccessful()).as(created.getBody()).isTrue();
        long paddedId = mapper.readTree(created.getBody()).get("id").asLong();
        try {
            grant(VENDOR, List.of("BULK_TRANSFER"));
            TestRestTemplate lookalike = restTemplate.withBasicAuth(padded, PASSWORD);
            assertThat(lookalike.getForEntity("/api/admin/rules/export", String.class).getStatusCode().value()).isEqualTo(403);
            JsonNode status = mapper.readTree(lookalike.getForEntity("/api/admin/status", String.class).getBody());
            assertThat(status.get("username").asText()).isEqualTo(padded);
            assertThat(status.get("canBulkTransfer").asBoolean()).isFalse();
            assertThat(vendor().getForEntity("/api/admin/rules/export", String.class).getStatusCode().value()).isEqualTo(200);
        } finally {
            adminClient().exchange("/api/admin/builtin-users/" + paddedId, HttpMethod.DELETE, null, String.class);
        }
    }

    @Test
    void aGrantForAnLdapAccountDoesNotApplyToALocalAccountWithTheSameName() throws Exception {
        // A self-registered local account named like an LDAP account signs in through the DAO
        // provider, so it must not claim the LDAP account's grant.
        assertThat(grant(VENDOR + "?source=LDAP", List.of("BULK_TRANSFER")).getStatusCode().value()).isEqualTo(200);
        try {
            assertThat(vendor().getForEntity("/api/admin/rules/export", String.class).getStatusCode().value()).isEqualTo(403);
            assertThat(status().get("canBulkTransfer").asBoolean()).isFalse();
        } finally {
            adminClient().exchange("/api/admin/account-permissions/" + VENDOR + "?source=LDAP", HttpMethod.DELETE, null, Void.class);
        }
    }

    @Test
    void differentlyCasedGrantsAreSeparateAndCanBeReplaced() throws Exception {
        // Exact identities all the way to the unique key: granting "Vendor-Transfer" and then
        // "vendor-transfer" in the same source must store two grants, not fail on a collation clash.
        try {
            assertThat(grant("Vendor-Transfer?source=LDAP", List.of("BULK_TRANSFER")).getStatusCode().value()).isEqualTo(200);
            assertThat(grant(VENDOR + "?source=LDAP", List.of("BULK_TRANSFER")).getStatusCode().value()).isEqualTo(200);
            assertThat(grant(VENDOR + "?source=LDAP", List.of("BULK_TRANSFER")).getStatusCode().value()).isEqualTo(200);
            JsonNode list = mapper.readTree(adminClient().getForEntity("/api/admin/account-permissions", String.class).getBody());
            assertThat(list.get("grants").findValuesAsText("username")).contains("Vendor-Transfer", VENDOR);
        } finally {
            adminClient().exchange("/api/admin/account-permissions/Vendor-Transfer?source=LDAP", HttpMethod.DELETE, null, Void.class);
            adminClient().exchange("/api/admin/account-permissions/" + VENDOR + "?source=LDAP", HttpMethod.DELETE, null, Void.class);
        }
    }

    @Test
    void grantsAreListedForAdministratorsAndCanNameAccountsOutsideTheBuiltInList() throws Exception {
        grant(VENDOR, List.of("BULK_TRANSFER"));
        grant("ldap.only.user?source=LDAP", List.of("BULK_TRANSFER"));
        JsonNode list = mapper.readTree(adminClient().getForEntity("/api/admin/account-permissions", String.class).getBody());
        assertThat(list.get("available").toString()).contains("BULK_TRANSFER");
        assertThat(list.get("sources").toString()).contains("LOCAL", "LDAP");
        assertThat(list.get("grants").findValuesAsText("username")).contains(VENDOR, "ldap.only.user");
        for (JsonNode grant : list.get("grants")) {
            if ("ldap.only.user".equals(grant.get("username").asText())) {
                assertThat(grant.get("source").asText()).isEqualTo("LDAP");
            } else if (VENDOR.equals(grant.get("username").asText())) {
                assertThat(grant.get("source").asText()).isEqualTo("LOCAL");
            }
        }
        adminClient().exchange("/api/admin/account-permissions/ldap.only.user?source=LDAP", HttpMethod.DELETE, null, Void.class);
        JsonNode after = mapper.readTree(adminClient().getForEntity("/api/admin/account-permissions", String.class).getBody());
        assertThat(after.get("grants").findValuesAsText("username")).doesNotContain("ldap.only.user");
    }

    @Test
    void invalidRequestsAreRejected() {
        assertThat(grant(VENDOR, List.of("EVERYTHING")).getStatusCode().value()).isEqualTo(400);
        var tooLong = grant("a".repeat(101), List.of("BULK_TRANSFER"));
        assertThat(tooLong.getStatusCode().value()).isEqualTo(400);
        assertThat(tooLong.getBody()).contains("INVALID_USERNAME");
        var unknownSource = grant(VENDOR + "?source=KERBEROS", List.of("BULK_TRANSFER"));
        assertThat(unknownSource.getStatusCode().value()).isEqualTo(400);
        assertThat(unknownSource.getBody()).contains("UNKNOWN_SOURCE");
    }

    @Test
    void deletingTheAccountRevokesItsGrants() throws Exception {
        grant(VENDOR, List.of("BULK_TRANSFER"));
        adminClient().exchange("/api/admin/builtin-users/" + vendorId, HttpMethod.DELETE, null, String.class);
        vendorId = null;
        JsonNode list = mapper.readTree(adminClient().getForEntity("/api/admin/account-permissions", String.class).getBody());
        assertThat(list.get("grants").findValuesAsText("username")).doesNotContain(VENDOR);
    }

    private TestRestTemplate vendor() {
        return restTemplate.withBasicAuth(VENDOR, PASSWORD);
    }

    private JsonNode status() throws Exception {
        return mapper.readTree(vendor().getForEntity("/api/admin/status", String.class).getBody());
    }

    private ResponseEntity<String> preview() {
        return vendor().exchange("/api/admin/rules/import/preview", HttpMethod.POST,
                json("{\"rules\":" + PORTABLE + ",\"connectionMappings\":{},\"excludedRows\":[]}"), String.class);
    }

    private ResponseEntity<String> grant(String username, List<String> permissions) {
        try {
            return adminClient().exchange("/api/admin/account-permissions/" + username, HttpMethod.PUT,
                    json(mapper.writeValueAsString(Map.of("permissions", permissions))), String.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpEntity<String> json(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }
}
