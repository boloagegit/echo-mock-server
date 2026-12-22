package com.echo.integration.http;

import com.echo.integration.base.BaseIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** Plain curl sends "Accept: *&#47;*" and some clients send no Accept header; both must reach the admin API. */
@TestPropertySource(properties = "echo.features.bulk-import-export-enabled=true")
class AdminApiDefaultAcceptIntegrationTest extends BaseIntegrationTest {

    private static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));

    @LocalServerPort
    int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void anonymousStatusReturnsJsonInsteadOfUnauthorized() throws Exception {
        for (String accept : new String[]{null, "*/*"}) {
            HttpResponse<String> response = get("/api/admin/status", accept, false);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        }
    }

    @Test
    void signedInCallsReturnJsonInsteadOfNotAcceptable() throws Exception {
        for (String path : new String[]{"/api/admin/rules", "/api/admin/logs", "/api/admin/http-target-connections"}) {
            assertThat(get(path, "*/*", true).statusCode()).as(path).isEqualTo(200);
        }
    }

    @Test
    void endpointsProducingAnotherTypeStayReachable() throws Exception {
        HttpResponse<String> response = get("/api/admin/rules/import-template", "*/*", true);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).contains("spreadsheetml");
    }

    @Test
    void protectedEndpointsStillRequireSignIn() throws Exception {
        assertThat(get("/api/admin/logs", "*/*", false).statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> get(String path, String accept, boolean signedIn) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (accept != null) {
            request.header("Accept", accept);
        }
        if (signedIn) {
            request.header("Authorization", BASIC);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
