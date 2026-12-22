package com.echo.integration.http;

import com.echo.config.CacheConfig;
import com.echo.dto.RuleDto;
import com.echo.entity.HttpRule;
import com.echo.entity.Protocol;
import com.echo.integration.base.BaseIntegrationTest;
import com.echo.repository.HttpRuleRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** Rules whose path contains {@code {name}}: new ones match any value, ones stored earlier keep matching what they matched. */
@TestPropertySource(properties = "echo.features.bulk-import-export-enabled=true")
class HttpPathTemplateIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private HttpRuleRepository httpRules;

    private String mock(String path) {
        ResponseEntity<String> response = restTemplate.getForEntity("/mock" + path, String.class);
        return response.getStatusCode() == HttpStatus.OK ? response.getBody() : String.valueOf(response.getStatusCode().value());
    }

    private RuleDto update(RuleDto rule) {
        ResponseEntity<RuleDto> response = adminClient().exchange("/api/admin/rules/" + rule.getId(), HttpMethod.PUT,
                new HttpEntity<>(rule), RuleDto.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    /** A rule as stored by a version that did not know the setting. */
    private RuleDto storedEarlier(String path, String body) {
        String id = createHttpRule(path, "GET", body).getId();
        HttpRule rule = httpRules.findById(id).orElseThrow();
        rule.setPathTemplate(null);
        httpRules.saveAndFlush(rule);
        cacheManager.getCache(CacheConfig.HTTP_RULES_CACHE).clear();
        return adminClient().getForObject("/api/admin/rules/" + id, RuleDto.class);
    }

    @Test
    void newRuleMatchesAnyValueAndTheMoreSpecificPathWins() {
        createHttpRule("/tpl/users/*", "GET", "other");
        assertThat(createHttpRule("/tpl/users/me/orders", "GET", "mine").getPathTemplate()).isNull();
        assertThat(createHttpRule("/tpl/users/{id}/orders", "GET", "orders").getPathTemplate()).isTrue();
        createHttpRule("/tpl/users/{id}/{list}", "GET", "list");

        assertThat(mock("/tpl/users/123/orders")).isEqualTo("orders");
        assertThat(mock("/tpl/users/abc/orders?page=1")).isEqualTo("orders");
        assertThat(mock("/tpl/users/me/orders")).isEqualTo("mine");
        assertThat(mock("/tpl/users/123/cards")).isEqualTo("list");
        assertThat(mock("/tpl/users/123")).isEqualTo("other");
        assertThat(mock("/tpl/users/123/orders/9")).isEqualTo("other");
    }

    @Test
    void ruleStoredEarlierKeepsItsBehaviourUntilTurnedOn() {
        createHttpRule("/tpl/old/*", "GET", "prefix");
        RuleDto old = storedEarlier("/tpl/old/{id}", "variable");
        assertThat(old.getPathTemplate()).isFalse();
        assertThat(mock("/tpl/old/1")).isEqualTo("prefix");

        // A client that does not know the setting sends the rule back without it
        old.setPathTemplate(null);
        old.setDescription("edited by an older client");
        RuleDto edited = update(old);
        assertThat(edited.getPathTemplate()).isFalse();
        assertThat(mock("/tpl/old/1")).isEqualTo("prefix");

        edited.setPathTemplate(true);
        RuleDto on = update(edited);
        assertThat(on.getPathTemplate()).isTrue();
        assertThat(mock("/tpl/old/1")).isEqualTo("variable");

        on.setPathTemplate(null);
        assertThat(update(on).getPathTemplate()).isTrue();
    }

    @Test
    void settingIsClearedWhenThePathHasNoVariables() {
        RuleDto rule = createHttpRule("/tpl/plain/{id}", "GET", "x");
        rule.setMatchKey("/tpl/plain/1");
        assertThat(update(rule).getPathTemplate()).isNull();
        assertThat(httpRules.findById(rule.getId()).orElseThrow().getPathTemplate()).isNull();
    }

    @Test
    void importedRulesKeepWhatTheySourceMatched() {
        // Exported before the setting existed, exported since, and a new rule from an OpenAPI file or a script
        JsonNode result = adminClient().postForObject("/api/admin/rules/import-batch", List.of(
                Map.of("exportVersion", 1, "protocol", "HTTP", "method", "GET", "matchKey", "/tpl/import/a/{id}", "responseBody", "a"),
                Map.of("exportVersion", 1, "protocol", "HTTP", "method", "GET", "matchKey", "/tpl/import/b/{id}", "responseBody", "b",
                        "pathTemplate", true),
                Map.of("protocol", "HTTP", "method", "GET", "matchKey", "/tpl/import/c/{id}", "responseBody", "c")), JsonNode.class);
        assertThat(result.path("imported").asInt()).isEqualTo(3);

        assertThat(mock("/tpl/import/a/1")).isEqualTo("404");
        assertThat(mock("/tpl/import/b/1")).isEqualTo("b");
        assertThat(mock("/tpl/import/c/1")).isEqualTo("c");
        RuleDto[] exported = adminClient().getForObject("/api/admin/rules/export", RuleDto[].class);
        assertThat(exported).extracting(RuleDto::getMatchKey, RuleDto::getPathTemplate).containsExactlyInAnyOrder(
                tuple("/tpl/import/a/{id}", false),
                tuple("/tpl/import/b/{id}", true),
                tuple("/tpl/import/c/{id}", true));
    }

    @Test
    void openApiPathsWorkRightAfterImport() {
        RuleDto rule = RuleDto.builder().protocol(Protocol.HTTP).method("GET").matchKey("/tpl/pets/{petId}").status(200)
                .responseBody("pet").build();
        assertThat(adminClient().postForEntity("/api/admin/rules/import-openapi/confirm", List.of(rule), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(mock("/tpl/pets/42")).isEqualTo("pet");
    }

    @Test
    void ruleFileCarriesTheSetting() {
        RuleDto rule = createHttpRule("/tpl/check/{id}/x", "GET", "checked");
        assertThat(mock("/tpl/check/1/x")).isEqualTo("checked");

        JsonNode file = adminClient().getForObject("/api/admin/rules/" + rule.getId() + "/manifest", JsonNode.class);
        assertThat(file.path("spec").path("pathTemplate").asBoolean()).isTrue();
        ((ObjectNode) file.path("spec")).put("pathTemplate", false);
        assertThat(adminClient().exchange("/api/admin/rules/" + rule.getId() + "/apply", HttpMethod.PUT,
                new HttpEntity<>(file), JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(mock("/tpl/check/1/x")).isEqualTo("404");
    }
}
