package com.echo.pipeline;

import com.echo.entity.HttpForwardTargetMode;
import com.echo.entity.HttpRule;
import com.echo.entity.HttpRuleAction;
import com.echo.service.ConditionMatcher;
import com.echo.service.HttpOutboundForwarder;
import com.echo.service.HttpRuleService;
import com.echo.service.MatchChainEntry;
import com.echo.service.RequestLogService;
import com.echo.service.RuleService;
import com.echo.service.ScenarioService;
import com.echo.util.CancellableStages;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * MockPipeline implementation of HTTP protocol
 * <p>
 * Implement HTTP-specific pipeline steps:
 * <ul>
 *   <li>candidate rule query: delegated to {@link HttpRuleService}</li>
 *   <li>response construction: template rendering + customization HTTP headers</li>
 *   <li>forward: delegated to non-blocking HTTP outbound client</li>
 * </ul>
 */
@Component
@Slf4j
public class HttpMockPipeline extends AbstractMockPipeline<HttpRule> {

    private static final String ORIGINAL_HOST_HEADER = "X-Original-Host";
    private static final String DEFAULT_HOST = "default";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final HttpRuleService httpRuleService;
    private final RestTemplate restTemplate;
    private final HttpOutboundForwarder outboundForwarder;

    @Autowired
    public HttpMockPipeline(ConditionMatcher conditionMatcher,
                            RuleService ruleService,
                            RequestLogService requestLogService,
                            HttpRuleService httpRuleService,
                            RestTemplate restTemplate,
                            HttpOutboundForwarder outboundForwarder,
                            ScenarioService scenarioService) {
        super(conditionMatcher, ruleService, requestLogService, scenarioService);
        this.httpRuleService = httpRuleService;
        this.restTemplate = restTemplate;
        this.outboundForwarder = outboundForwarder;
    }

    /** Test-compatible constructor retaining the legacy direct forwarding seam. */
    public HttpMockPipeline(ConditionMatcher conditionMatcher,
                            RuleService ruleService,
                            RequestLogService requestLogService,
                            HttpRuleService httpRuleService,
                            RestTemplate restTemplate,
                            HttpOutboundForwarder outboundForwarder) {
        this(conditionMatcher, ruleService, requestLogService, httpRuleService,
                restTemplate, outboundForwarder, null);
    }

    @Override
    protected List<HttpRule> findCandidateRules(MockRequest request) {
        return httpRuleService.findPreparedHttpRules(
                request.getTargetHost(), request.getPath(), request.getMethod());
    }

    @Override
    protected List<HttpRule> findFreshCandidateRules(MockRequest request) {
        return httpRuleService.freshCandidates(
                request.getTargetHost(), request.getPath(), request.getMethod());
    }

    @Override
    protected MockResponse buildResponse(HttpRule rule, MockRequest request, String responseBody) {
        // Parse customization HTTP headers
        Map<String, String> responseHeaders = parseHttpHeaders(rule.getHttpHeaders());

        int status = rule.getHttpStatus() != null ? rule.getHttpStatus() : 200;

        return MockResponse.builder()
                .status(status)
                .body(responseBody)
                .headers(responseHeaders)
                .matched(true)
                .forwarded(false)
                .build();
    }

    @Override
    protected MockResponse forward(MockRequest request) {
        if (outboundForwarder != null) {
            var defaultForward = outboundForwarder.forwardDefault(request);
            if (defaultForward.isPresent()) {
                return defaultForward.get();
            }
        }

        if (!hasOriginalHost(request)) {
            return handleNoMatch(request);
        }

        return forwardToOriginalHost(request);
    }

    @Override
    protected CompletionStage<MockResponse> forwardAsync(MockRequest originalRequest) {
        MockRequest request = prepareForwardRequest(originalRequest);
        if (outboundForwarder == null) {
            return CompletableFuture.completedFuture(forward(request));
        }
        return CancellableStages.thenCompose(
                outboundForwarder.forwardDefaultAsync(request), defaultForward -> {
            request.getWorkContext().checkActive();
            if (defaultForward.isPresent()) {
                return CompletableFuture.completedFuture(defaultForward.orElseThrow());
            }
            if (!hasOriginalHost(request)) {
                return CompletableFuture.completedFuture(handleNoMatch(request));
            }
            return outboundForwarder.forwardOriginalHostAsync(request, false);
        });
    }

    /** Legacy X-Original-Host forwarding used only when no default profile exists. */
    private MockResponse forwardToOriginalHost(MockRequest request) {
        String targetHost = request.getTargetHost();
        String url = "https://" + targetHost + request.getPath();
        if (request.getQueryString() != null && !request.getQueryString().isEmpty()) {
            url += "?" + request.getQueryString();
        }

        log.debug("Proxy forwarding to: {} {}", request.getMethod(), url);

        try {
            HttpHeaders headers = new HttpHeaders();
            if (request.getHeaders() != null) {
                request.getHeaders().forEach((name, value) -> {
                    if (!name.equalsIgnoreCase(ORIGINAL_HOST_HEADER)
                            && !name.equalsIgnoreCase("host")
                            && !name.equalsIgnoreCase("content-length")) {
                        headers.add(name, value);
                    }
                });
            }

            HttpEntity<String> entity = new HttpEntity<>(request.getBody(), headers);
            HttpMethod httpMethod = HttpMethod.valueOf(request.getMethod().toUpperCase(Locale.ROOT));

            ResponseEntity<String> response = restTemplate.exchange(url, httpMethod, entity, String.class);

            log.debug("Proxy response: status={}", response.getStatusCode());
            int statusCode = response.getStatusCode().value();

            return MockResponse.builder()
                    .status(statusCode)
                    .body(response.getBody())
                    .matched(false)
                    .forwarded(true)
                    .build();

        } catch (Exception e) {
            log.debug("Proxy error: {}", e.getMessage());
            String errorMsg = e.getMessage();
            if (errorMsg != null && errorMsg.length() > 255) {
                errorMsg = errorMsg.substring(0, 255);
            }

            return MockResponse.builder()
                    .status(502)
                    .body("Proxy error: " + e.getMessage())
                    .matched(false)
                    .forwarded(true)
                    .proxyError(errorMsg)
                    .build();
        }
    }

    @Override
    protected boolean shouldForward(MockRequest request) {
        return outboundForwarder != null || hasOriginalHost(request);
    }

    private boolean hasOriginalHost(MockRequest request) {
        return request.getTargetHost() != null && !DEFAULT_HOST.equals(request.getTargetHost());
    }

    @Override
    protected MockResponse handleNoMatch(MockRequest request) {
        return MockResponse.builder()
                .status(404)
                .body("No mock rule found for: " + request.getMethod() + " " + request.getPath())
                .matched(false)
                .forwarded(false)
                .build();
    }

    @Override
    protected boolean shouldForwardMatchedRule(HttpRule rule, MockRequest request) {
        return HttpRuleAction.FORWARD.equals(rule.getAction());
    }

    @Override
    protected MockResponse forwardMatchedRule(HttpRule rule, MockRequest request) {
        if (outboundForwarder != null) {
            return forwardMatchedRuleAsync(rule, request).toCompletableFuture().join();
        }
        request = com.echo.service.HttpForwardOverrides.apply(request, rule.getForwardOverrides());
        HttpForwardTargetMode mode = rule.getForwardTargetMode() == null
                ? HttpForwardTargetMode.ORIGINAL_HOST : rule.getForwardTargetMode();
        if (mode == HttpForwardTargetMode.ORIGINAL_HOST && rule.getForwardOriginalHost() == null) {
            if (hasOriginalHost(request)) return forwardToOriginalHost(request);
            return MockResponse.builder().status(502)
                    .body("Proxy error: X-Original-Host is required for this forwarding rule")
                    .matched(true).forwarded(true)
                    .proxyError("X-Original-Host is required for this forwarding rule").build();
        }
        return MockResponse.builder().status(502).body("Proxy error: HTTP profile forwarder unavailable")
                .matched(true).forwarded(true).proxyError("HTTP profile forwarder unavailable").build();
    }

    @Override
    protected CompletionStage<MockResponse> forwardMatchedRuleAsync(HttpRule rule,
                                                                     MockRequest request) {
        if (outboundForwarder == null) {
            return CompletableFuture.completedFuture(forwardMatchedRule(rule, request));
        }
        request = prepareForwardRequest(request);
        request = com.echo.service.HttpForwardOverrides.apply(request, rule.getForwardOverrides());
        HttpForwardTargetMode mode = rule.getForwardTargetMode() == null
                ? HttpForwardTargetMode.ORIGINAL_HOST : rule.getForwardTargetMode();
        if (mode == HttpForwardTargetMode.ORIGINAL_HOST) {
            if (rule.getForwardOriginalHost() != null) {
                request = request.toBuilder().targetHost(rule.getForwardOriginalHost()).build();
            }
            return outboundForwarder.forwardOriginalHostAsync(request, true);
        }
        return outboundForwarder.forwardAsync(request, rule.getHttpTargetConnectionId(),
                mode == HttpForwardTargetMode.DEFAULT_CONNECTION);
    }

    private MockRequest prepareForwardRequest(MockRequest request) {
        boolean useBytes = request.isAcceptsUtf8ForwardBody() && !requiresFullResponseBody();
        return useBytes == request.isUseUtf8ForwardBody() ? request
                : request.toBuilder().useUtf8ForwardBody(useBytes).build();
    }

    @Override
    protected boolean hasCondition(HttpRule rule) {
        return rule.getMatchSpec() != null
                || (rule.getBodyCondition() != null && !rule.getBodyCondition().isBlank())
                || (rule.getQueryCondition() != null && !rule.getQueryCondition().isBlank())
                || (rule.getHeaderCondition() != null && !rule.getHeaderCondition().isBlank());
    }

    /** Read current rule fields directly; avoid a temporary ConditionSet in managed matching. */
    @Override
    protected ConditionMatcher.RuleConditions resolveMatchConditions(
            HttpRule rule, ConditionMatcher.RuleConditions reusable) {
        return resolveMatchConditions(
                reusable,
                rule.getMatchSpec(),
                rule.getBodyCondition(),
                rule.getQueryCondition(),
                rule.getHeaderCondition());
    }

    @Override
    protected List<ConditionMatcher.RuleConditions> collectBodyConditions(
            List<ConditionMatcher.RuleConditions> collected,
            HttpRule rule,
            ConditionMatcher.RuleConditions reusable) {
        return collectBodyConditions(
                collected,
                reusable,
                rule.getMatchSpec(),
                rule.getBodyCondition(),
                rule.getQueryCondition(),
                rule.getHeaderCondition());
    }

    @Override
    protected ConditionSet extractConditions(HttpRule rule) {
        return ConditionSet.builder()
                .bodyCondition(rule.getBodyCondition())
                .queryCondition(rule.getQueryCondition())
                .headerCondition(rule.getHeaderCondition())
                .matchSpec(rule.getMatchSpec())
                .build();
    }

    @Override
    protected MatchChainEntry createMatchChainEntry(HttpRule rule, String reason) {
        return MatchChainEntry.fromHttp(rule, reason);
    }

    // ==================== Private Helpers ====================

    private static final Cache<String, Map<String, String>> HTTP_HEADERS_CACHE = Caffeine.newBuilder()
            .maximumSize(2_048)
            .build();

    private Map<String, String> parseHttpHeaders(String httpHeadersJson) {
        if (httpHeadersJson == null || httpHeadersJson.isBlank()) {
            return Collections.emptyMap();
        }
        return HTTP_HEADERS_CACHE.get(httpHeadersJson, this::parseHttpHeadersUncached);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> parseHttpHeadersUncached(String httpHeadersJson) {
        try {
            Map<String, Object> raw = OBJECT_MAPPER.readValue(httpHeadersJson, Map.class);
            if (raw == null || raw.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, String> result = new java.util.LinkedHashMap<>(raw.size());
            raw.forEach((k, v) -> {
                if (k != null && v != null) {
                    result.put(k, String.valueOf(v));
                }
            });
            return Collections.unmodifiableMap(result);
        } catch (Exception e) {
            log.warn("Failed to parse httpHeaders: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }
}
