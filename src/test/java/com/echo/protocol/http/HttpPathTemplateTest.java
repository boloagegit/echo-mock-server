package com.echo.protocol.http;

import com.echo.entity.HttpRule;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code {name}} in rule paths ({@link HttpRule#getPathTemplate()}). */
class HttpPathTemplateTest {

    private static final Pattern VARIABLE = Pattern.compile("\\{[\\p{L}\\p{Nd}_.-]+}");

    private static HttpRule rule(String path, Boolean pathTemplate) {
        return HttpRule.builder().matchKey(path).pathTemplate(pathTemplate).build();
    }

    @ParameterizedTest
    @CsvSource({
            "/users/{id}/orders, /users/123/orders, true",
            "/users/{id}/orders, /users/王/orders, true",
            "/users/{id}/orders, /users/{id}/orders, true",
            "/users/{id}/orders, /users//orders, false",
            "/users/{id}/orders, /users/1/2/orders, false",
            "/users/{id}/orders, /users/123/orders/, false",
            "/users/{id}/orders, /users/123, false",
            "/users/{id}, /users/123, true",
            "/users/{id}, /users/, false",
            "/users/{id}, /Users/123, false",
            "/{a}/{b}, /x/y, true",
            "/{a}/{b}, /x, false",
            "/files/{name}.json, /files/a.b.json, true",
            "/files/{name}.json, /files/a.json.json, true",
            "/files/{name}.json, /files/a.xml, false",
            "/files/{name}.json, /files/.json, false",
            "/v{major}.{minor}/x, /v1.2.3/x, true",
            "/users/{id}/*, /users/1/a/b, true",
            "/users/{id}/*, /users/1/, true",
            "/users/{id}/*, /users/1, false",
            "/{user-id}/{a.b}/{c_d}, /1/2/3, true",
            // Not variable names: plain text
            "/a/{}, /a/b, false",
            "/a/{}, /a/{}, true",
            "/a/{b, /a/xb, false",
            "/a/{b c}, /a/x, false",
            "/a/{id:[0-9]+}, /a/1, false",
            "/a/{{id}}, /a/{1}, true",
    })
    void variablesStandForOneOrMoreCharactersOfOneSegment(String path, String request, boolean expected) {
        assertThat(HttpPathPattern.matches(rule(path, true), request)).isEqualTo(expected);
    }

    @Test
    void bracesArePlainTextUnlessTheRuleSaysOtherwise() {
        for (Boolean off : new Boolean[] {null, false}) {
            HttpRule stored = rule("/users/{id}", off);
            assertThat(HttpPathPattern.matches(stored, "/users/1")).isFalse();
            assertThat(HttpPathPattern.matches(stored, "/users/{id}")).isTrue();
            assertThat(HttpPathPattern.isExact(stored)).isTrue();
            assertThat(HttpPathPattern.variableCount(stored)).isZero();
            HttpRule prefix = rule("/users/{id}/*", off);
            assertThat(HttpPathPattern.matches(prefix, "/users/1/x")).isFalse();
            assertThat(HttpPathPattern.matches(prefix, "/users/{id}/x")).isTrue();
        }
    }

    @Test
    void settingWithoutVariablesChangesNothing() {
        assertThat(HttpPathPattern.isExact(rule("/users", true))).isTrue();
        assertThat(HttpPathPattern.matches(rule("/users/*", true), "/users/1/2")).isTrue();
        assertThat(HttpPathPattern.matches(rule("*", true), "/users/1/2")).isTrue();
        assertThat(HttpPathPattern.matches(rule(null, true), "/users")).isFalse();
        assertThat(HttpPathPattern.matches(rule("/users/{id}", true), null)).isFalse();
    }

    @Test
    void samplePathUsesTheNamesAsValues() {
        assertThat(HttpPathPattern.samplePath("/users/{id}/files/{name}.json/{}")).isEqualTo("/users/id/files/name.json/{}");
    }

    @Property(tries = 5000)
    void matchesTheEquivalentRegularExpression(@ForAll("patterns") String path, @ForAll("requests") String request) {
        assertThat(HttpPathPattern.matches(rule(path, true), request)).as("%s ~ %s", path, request)
                .isEqualTo(path.equals(request) || regex(path).matcher(request).matches());
        if (HttpPathPattern.matches(rule(path, true), request)) {
            assertThat(request).startsWith(HttpPathPattern.commonPrefix(rule(path, true)));
        }
    }

    @Property(tries = 5000)
    void aCoveringPathMatchesEverythingTheOtherPathMatches(@ForAll("patterns") String broader, @ForAll("patterns") String narrower,
                                                           @ForAll("requests") String request) {
        HttpRule broad = rule(broader, true);
        HttpRule narrow = rule(narrower, true);
        if (HttpPathPattern.covers(broad, narrow) && HttpPathPattern.matches(narrow, request)) {
            assertThat(HttpPathPattern.matches(broad, request)).as("%s covers %s: %s", broader, narrower, request).isTrue();
        }
        assertThat(HttpPathPattern.covers(broad, broad)).as("%s covers itself", broader).isTrue();
    }

    @Provide
    Arbitrary<String> patterns() {
        return Arbitraries.of("a", "b", "/", "{x}", "{y}", "{", "}", "ab", "/a/")
                .list().ofMinSize(1).ofMaxSize(6).map(parts -> "/" + String.join("", parts))
                .flatMap(path -> Arbitraries.of(path, path, path + "/*"));
    }

    @Provide
    Arbitrary<String> requests() {
        return Arbitraries.of("a", "b", "/", "{", "}", "x").list().ofMaxSize(8).map(parts -> "/" + String.join("", parts));
    }

    private static Pattern regex(String path) {
        boolean prefix = path.endsWith("/*");
        String fixed = prefix ? path.substring(0, path.length() - 1) : path;
        StringBuilder regex = new StringBuilder();
        Matcher variables = VARIABLE.matcher(fixed);
        int from = 0;
        while (variables.find()) {
            regex.append(Pattern.quote(fixed.substring(from, variables.start()))).append("[^/]+");
            from = variables.end();
        }
        return Pattern.compile(regex.append(Pattern.quote(fixed.substring(from))).append(prefix ? ".*" : "").toString());
    }
}
