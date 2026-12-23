package com.echo.integration.http;

import com.echo.integration.base.BaseIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Import size limits: JSON imports may exceed the server-wide request limit up to their own limit,
 * uploads are limited per file, and anything too large gets an explained 413 instead of an empty
 * 413 or a 401 from the security chain.
 */
@TestPropertySource(properties = {
        "echo.features.bulk-import-export-enabled=true",
        "server.undertow.max-http-post-size=32768",
        "echo.import.max-json-size=256KB",
        "spring.servlet.multipart.max-file-size=64KB"
})
class ImportUploadLimitIntegrationTest extends BaseIntegrationTest {

    private static final String BOUNDARY = "echo-upload-limit-test";
    private static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));

    @LocalServerPort
    int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void jsonImportAboveTheServerWideLimitIsAccepted() throws Exception {
        HttpResponse<String> response = send(json("/api/admin/rules/import/preview",
                HttpRequest.BodyPublishers.ofString(importJson(100 * 1024))));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"total\":1");
    }

    @Test
    void responseImportAboveTheServerWideLimitIsAccepted() throws Exception {
        String responses = "[{\"name\":\"large\",\"body\":\"" + "x".repeat(100 * 1024) + "\"}]";
        HttpResponse<String> response = send(json("/api/admin/responses/import-batch",
                HttpRequest.BodyPublishers.ofString(responses)));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"imported\":1");
    }

    @Test
    void otherAdminEndpointsKeepTheServerWideLimit() throws Exception {
        HttpResponse<String> response;
        try {
            response = send(json("/api/admin/rules",
                    HttpRequest.BodyPublishers.ofString(importJson(100 * 1024))));
        } catch (java.io.IOException closed) {
            // The server may close the connection before its 413 reaches a client still sending the body.
            return;
        }

        assertThat(response.statusCode()).isEqualTo(413);
    }

    @Test
    void jsonImportAboveItsOwnLimitIsExplained() throws Exception {
        HttpResponse<String> response = send(json("/api/admin/rules/import/confirm",
                HttpRequest.BodyPublishers.ofString(importJson(300 * 1024))));

        assertTooLarge(response, 262144);
    }

    @Test
    void oversizedUploadWithContentLengthIsRejectedBeforeAuthenticationReadsIt() throws Exception {
        HttpResponse<String> response = send(upload("/api/admin/rules/import-excel/parse",
                HttpRequest.BodyPublishers.ofByteArray(multipart(400 * 1024))));

        assertTooLarge(response, 65536);
    }

    @Test
    void oversizedChunkedUploadIsRejectedWhenTheLimitIsReachedWhileParsing() throws Exception {
        byte[] body = multipart(400 * 1024);
        HttpResponse<String> response = send(upload("/api/admin/rules/import-openapi/preview",
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body))));

        assertTooLarge(response, 65536);
    }

    @Test
    void uploadAboveTheServerWideLimitButWithinTheFileLimitReachesTheParser() throws Exception {
        HttpResponse<String> response = send(upload("/api/admin/rules/import-excel/parse",
                HttpRequest.BodyPublishers.ofByteArray(multipart(48 * 1024))));

        // Not a real workbook, so the parser answers; no size limit did.
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("EXCEL_PARSE_FAILED");
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertTooLarge(HttpResponse<String> response, long maxBytes) {
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.body()).contains("\"code\":\"IMPORT_TOO_LARGE\"").contains("\"maxBytes\":" + maxBytes);
    }

    private HttpRequest json(String path, HttpRequest.BodyPublisher body) {
        return request(path, "application/json", body);
    }

    private HttpRequest upload(String path, HttpRequest.BodyPublisher body) {
        return request(path, "multipart/form-data; boundary=" + BOUNDARY, body);
    }

    private HttpRequest request(String path, String contentType, HttpRequest.BodyPublisher body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", BASIC)
                .header("Accept", "application/json")
                .header("Content-Type", contentType)
                .POST(body)
                .build();
    }

    /** One exported HTTP rule whose response body pads the request to about {@code bytes}. */
    private static String importJson(int bytes) {
        char[] padding = new char[bytes];
        Arrays.fill(padding, 'x');
        return "{\"rules\":[{\"exportVersion\":1,\"protocol\":\"HTTP\",\"matchKey\":\"/size-limit\","
                + "\"method\":\"GET\",\"status\":200,\"responseId\":1,\"enabled\":true,"
                + "\"responseBody\":\"" + new String(padding) + "\"}],\"connectionMappings\":{}}";
    }

    private static byte[] multipart(int fileBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"rules.xlsx\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        byte[] file = new byte[fileBytes];
        Arrays.fill(file, (byte) 'x');
        out.writeBytes(file);
        out.writeBytes(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }
}
