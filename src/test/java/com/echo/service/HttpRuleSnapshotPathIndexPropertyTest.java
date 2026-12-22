package com.echo.service;

import com.echo.entity.HttpRule;
import com.echo.protocol.http.HttpPathPattern;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The candidates found in the path index of the rule snapshot are exactly the same as "taking out all the candidates of host + method and comparing the paths one by one", and the order is also the same.
 * {@code {name}} rules come after exact rules and before {@code /x/*} rules of the same priority, and never change the order of the others.
 */
class HttpRuleSnapshotPathIndexPropertyTest {

    private static final List<String> RULE_PATHS = Arrays.asList(
            "/orders", "/orders/1", "/orders/2", "/orders/*", "/orders/1/*", "/items", "/items/*", "*", "/", "/*",
            "/orders/*/x", "/orders/{id}", "/orders/{id}/{part}", "/orders/{id}/*", null);
    private static final List<String> REQUEST_PATHS = Arrays.asList(
            "/orders", "/orders/", "/orders/1", "/orders/2", "/orders/3", "/orders/1/a", "/orders/*", "/orders/{id}", "/items",
            "/items/9", "/", "/other", "*", "", null);
    private static final List<String> METHODS = Arrays.asList("GET", "get", "POST", null);
    private static final List<String> HOSTS = Arrays.asList("a.test", "b.test", "", null);

    @Property(tries = 500)
    void pathIndexReturnsTheSameRulesInTheSameOrder(@ForAll("ruleSets") List<HttpRule> rules) {
        HttpRuleSnapshot snapshot = new HttpRuleSnapshot(rules, HttpRuleService.HTTP_RULE_ORDER, null);

        for (String host : List.of("a.test", "b.test", "unknown.test")) {
            for (String method : List.of("GET", "Get", "POST", "PUT")) {
                for (String path : REQUEST_PATHS) {
                    List<HttpRule> expected = snapshot.candidates(host, method).stream()
                            .filter(rule -> HttpPathPattern.matches(rule, path))
                            .toList();
                    List<HttpRule> actual = snapshot.candidates(host, method, path);
                    if (expected.stream().noneMatch(HttpPathPattern::usesVariables)) {
                        assertThat(actual).as("host=%s method=%s path=%s", host, method, path)
                                .containsExactlyElementsOf(expected);
                    } else {
                        assertThat(actual).as("host=%s method=%s path=%s", host, method, path)
                                .containsExactlyInAnyOrderElementsOf(expected);
                        assertThat(withoutVariables(actual)).containsExactlyElementsOf(withoutVariables(expected));
                        assertVariablesComeBetweenExactAndPrefix(actual);
                    }
                }
            }
        }
    }

    private static List<HttpRule> withoutVariables(List<HttpRule> rules) {
        return rules.stream().filter(rule -> HttpPathPattern.variableCount(rule) == 0).toList();
    }

    private static void assertVariablesComeBetweenExactAndPrefix(List<HttpRule> actual) {
        for (int i = 0; i < actual.size(); i++) {
            for (int j = i + 1; j < actual.size(); j++) {
                HttpRule earlier = actual.get(i);
                HttpRule later = actual.get(j);
                if ("*".equals(later.getMatchKey())) {
                    continue;
                }
                assertThat(earlier.getPriority()).isGreaterThanOrEqualTo(later.getPriority());
                if (!earlier.getPriority().equals(later.getPriority())) {
                    continue;
                }
                int earlierVariables = HttpPathPattern.variableCount(earlier);
                int laterVariables = HttpPathPattern.variableCount(later);
                if (earlierVariables > 0) {
                    assertThat(HttpPathPattern.isExact(later)).isFalse();
                    assertThat(laterVariables == 0 || laterVariables >= earlierVariables).isTrue();
                }
                if (laterVariables > 0 && HttpPathPattern.isPrefix(earlier)) {
                    // Only an exact rule in between, placed by host or creation time, keeps a prefix rule ahead
                    assertThat(actual.subList(i + 1, j)).anyMatch(HttpPathPattern::isExact);
                }
            }
        }
    }

    @Provide
    Arbitrary<List<HttpRule>> ruleSets() {
        Arbitrary<HttpRule> rule = Combinators.combine(
                Arbitraries.of(HOSTS),
                Arbitraries.of(METHODS),
                Arbitraries.of(RULE_PATHS),
                Arbitraries.integers().between(0, 3),
                Arbitraries.of(true, false),
                Arbitraries.of(true, true, false, null)
        ).as((host, method, path, priority, conditional, pathTemplate) -> {
            HttpRule built = HttpRule.builder()
                    .targetHost(host).method(method).matchKey(path).pathTemplate(pathTemplate)
                    .priority(priority)
                    .bodyCondition(conditional ? "a=1" : null)
                    .build();
            return built;
        });
        return rule.list().ofMinSize(0).ofMaxSize(40).map(list -> {
            List<HttpRule> withIds = new ArrayList<>(list.size());
            LocalDateTime base = LocalDateTime.of(2026, 1, 1, 0, 0);
            for (int i = 0; i < list.size(); i++) {
                HttpRule r = list.get(i);
                r.setId(String.format("r%03d", i));
                r.setCreatedAt(base.plusSeconds(i));
                withIds.add(r);
            }
            return withIds;
        });
    }
}
