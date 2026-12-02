package com.echo.pipeline;

import com.echo.core.engine.RuleSelector;
import com.echo.core.match.BodyRequirements;
import com.echo.core.match.RegexStackCapacityException;
import com.echo.entity.BaseRule;
import com.echo.entity.FaultType;
import com.echo.entity.Protocol;
import com.echo.service.ConditionMatcher;
import com.echo.service.MatchChainEntry;
import com.echo.service.MatchDescriptionBuilder;
import com.echo.service.MatchResult;
import com.echo.service.RequestLogService;
import com.echo.service.RequestLogUnavailableException;
import com.echo.service.ResponseTemplateService;
import com.echo.service.RuleCandidates;
import com.echo.service.RuleService;
import com.echo.service.ScenarioService;
import com.echo.service.ServeEvent;
import com.echo.service.ServeEventDispatcher;
import com.echo.service.ServeEventListener;
import com.echo.util.CancellableStages;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Abstract Mock Pipeline — Template Method pattern
 * <p>
 * Define the execution sequence of each step of pipeline. The common steps are implemented by the base class.
 * Protocol-specific steps are overridden by subclasses.
 *
 * @param <T> Rule type (HttpRule or JmsRule)
 * @see com.echo.entity.BaseRule
 */
@Slf4j
public abstract class AbstractMockPipeline<T extends BaseRule> {

    protected final ConditionMatcher conditionMatcher;
    protected final RuleService ruleService;
    protected final RequestLogService requestLogService;
    protected final ScenarioService scenarioService;
    private final List<Responder<T>> responders;
    private ServeEventDispatcher serveEvents;
    private ResponseTemplateService templateService;

    @Autowired(required = false)
    private com.echo.service.ResponseSnapshotReads responseSnapshotReads;

    public record StableSelection<R extends BaseRule>(
            List<R> candidates,
            ConditionMatcher.PreparedBody preparedBody,
            MatchResult<R> match,
            String rawBody,
            boolean bodyCaptured,
            com.echo.service.VersionedResponseBody cachedBody) {
        public StableSelection {
            // Keep snapshot-owned handles; only caller-supplied collections need a copy.
            if (candidates != null && !(candidates instanceof com.echo.service.RuleCandidates<?>)) {
                candidates = List.copyOf(candidates);
            }
        }

        public StableSelection(
                List<R> candidates,
                ConditionMatcher.PreparedBody preparedBody,
                MatchResult<R> match,
                String rawBody,
                boolean bodyCaptured) {
            this(candidates, preparedBody, match, rawBody, bodyCaptured, null);
        }
    }

    /** No scenario transitions, rendering, forwarding or streaming may run in this selection step. */
    public StableSelection<T> selectStable(
            MockRequest request, java.util.function.Predicate<T> readsBody) {
        request.getWorkContext().checkActive();
        List<T> candidates = findCandidateRules(request);
        ConditionMatcher.PreparedBody prepared =
                request.getPreparedBody() != null
                        ? request.getPreparedBody()
                        : prepareBodyForMatching(request, candidates);
        try {
            return capture(request, candidates, prepared, readsBody, false);
        } catch (com.echo.service.ResponseRevisionChanged changed) {
            if (responseSnapshotReads == null) throw changed;
            // Exactly one authoritative transaction; never retry until concurrent edits stop.
            return responseSnapshotReads.fallback(
                    () -> {
                        request.getWorkContext().checkActive();
                        List<T> fresh = findFreshCandidateRules(request);
                        request.getWorkContext().checkActive();
                        ConditionMatcher.PreparedBody body = prepareBodyForMatching(request, fresh);
                        return capture(request, fresh, body, readsBody, true);
                    });
        }
    }

    private StableSelection<T> capture(
            MockRequest request,
            List<T> candidates,
            ConditionMatcher.PreparedBody prepared,
            java.util.function.Predicate<T> readsBody,
            boolean authoritative) {
        request.getWorkContext().checkActive();
        MatchResult<T> match =
                matchRule(candidates, prepared, request.getQueryString(), request.getHeaders());
        String body = null;
        com.echo.service.VersionedResponseBody cachedBody = null;
        boolean captured = match.isMatched() && readsBody.test(match.getMatchedRule());
        if (captured) {
            T rule = match.getMatchedRule();
            request.getWorkContext().checkActive();
            if (rule.getResponseId() == null) {
                body = "";
            } else if (authoritative) {
                body = ruleService.findUncachedResponseBodyById(rule.getResponseId());
            } else if (match.getResponseRevision() != null) {
                com.echo.service.VersionedResponseBody v =
                        ruleService.findVersionedResponseBodyById(
                                rule.getResponseId(), match.getResponseRevision());
                if (v != null) {
                    cachedBody = v;
                    body = v.body() == null ? "" : v.body();
                } else {
                    body = ruleService.findResponseBodyById(
                            rule.getResponseId(), match.getResponseRevision());
                }
            } else {
                var opt = ruleService.findVersionedResponseBodyById(rule.getResponseId());
                if (opt != null && opt.isPresent()) {
                    cachedBody = opt.get();
                    body = cachedBody.body() == null ? "" : cachedBody.body();
                } else {
                    body = ruleService.findResponseBodyById(rule.getResponseId()).orElse("");
                }
            }
        }
        request.getWorkContext().checkActive();
        return new StableSelection<>(candidates, prepared, match, body, captured, cachedBody);
    }

    /** HTTP/JMS implementations bypass published caches inside an authoritative transaction. */
    protected List<T> findFreshCandidateRules(MockRequest request) {
        return findCandidateRules(request);
    }

    protected AbstractMockPipeline(ConditionMatcher conditionMatcher,
                                   RuleService ruleService,
                                   RequestLogService requestLogService,
                                   ScenarioService scenarioService) {
        this.conditionMatcher = conditionMatcher;
        this.ruleService = ruleService;
        this.requestLogService = requestLogService;
        this.scenarioService = scenarioService;
        this.responders = List.of(new FaultResponder(), new ForwardResponder(), new MockResponder());
        this.serveEvents = ServeEventDispatcher.of(requestLogService, List.of());
    }

    /** listener other than the request record (such as indicators, Webhook); the request record is always ranked first. */
    @Autowired(required = false)
    public void setServeEventListeners(List<ServeEventListener> listeners) {
        this.serveEvents = ServeEventDispatcher.of(requestLogService, listeners);
    }

    /** Response template; all protocols share the same rendering step before generating a response (see {@link #ruleResponseBody}). */
    @Autowired
    public void setTemplateService(ResponseTemplateService templateService) {
        this.templateService = templateService;
    }

    // ==================== Template Method: Main process ====================

    /**
     * Execute pipeline main process (Template Method)
     * <p>
     * Steps: findCandidateRules → prepareBody → matchRule → buildResponse/forward/handleNoMatch → recordLog → Return PipelineResult
     */
    public PipelineResult execute(MockRequest request) {
        try {
            return executeAsync(request).toCompletableFuture().join();
        } catch (CompletionException e) {
            Throwable cause = unwrap(e);
            if (cause instanceof RequestLogUnavailableException logUnavailable) {
                throw logUnavailable;
            }
            throw e;
        }
    }

    /**
     * Executing pipeline and allowing the protocol implementation to complete the slow I/O asynchronously.
     * The Mock response is completed directly in the original request thread without adding additional scheduling costs.
     */
    public CompletionStage<PipelineResult> executeAsync(MockRequest request) {
        long startTime = System.currentTimeMillis();

        try {
            request.getWorkContext().checkActive();
            long matchStart = System.currentTimeMillis();
            StableSelection<T> selection =
                    selectStable(
                            request, rule -> responderFor(rule, request).requiresResponseBody());
            List<T> candidates = selection.candidates();
            ConditionMatcher.PreparedBody preparedBody = selection.preparedBody();
            MatchResult<T> matchResult = selection.match();
            int matchTimeMs = (int) (System.currentTimeMillis() - matchStart);

            boolean hasActiveListeners = serveEvents.hasActiveListeners();
            String matchChainJson = hasActiveListeners
                    ? MatchDescriptionBuilder.toMatchChainJson(matchResult.getMatchChain(), matchResult.isMatched())
                    : null;

            CompletionStage<MockResponse> responseStage = null;
            MockResponse immediateResponse = null;
            String ruleId;
            long delayMs;
            String faultTypeName = null;
            String scenarioName = null;
            String scenarioFromState = null;
            String scenarioNewState = null;

            if (matchResult.isMatched()) {
                T rule = matchResult.getMatchedRule();
                Responder<T> responder = responderFor(rule, request);
                if (request.getTrace().enabled()) {
                    request.getTrace().event("ROUTE", "ruleId", rule.getId(), "ruleVersion", rule.getVersion(),
                            "responseId", rule.getResponseId(), "mode", responder.mode(),
                            "endpoint", request.getEndpointValue() != null ? request.getEndpointValue() : request.getPath());
                }
                ruleId = rule.getId();
                delayMs = calculateDelay(
                    rule.getDelayMs() != null ? rule.getDelayMs() : 0,
                    rule.getMaxDelayMs()
                );

                // 4a. Scenario state transition (before generating response)
                request.getWorkContext().checkActive();
                ScenarioTransition scenarioTransition = advanceScenarioState(rule);
                if (scenarioTransition != null) {
                    scenarioName = scenarioTransition.name();
                    scenarioFromState = scenarioTransition.fromState();
                    scenarioNewState = scenarioTransition.toState();
                }

                // 4b. Response generated by responder
                request.getWorkContext().checkActive();
                ResponsePlan plan =
                        selection.bodyCaptured()
                                ? responder.respondWithBody(rule, request, selection.rawBody())
                                : responder.respond(rule, request);
                if (plan instanceof ResponsePlan.Content content) {
                    immediateResponse = content.response();
                    if (selection.cachedBody() != null
                            && immediateResponse.getCachedBody() == null
                            && immediateResponse.getUtf8Body() == null
                            && !selection.cachedBody().hasTemplate()) {
                        immediateResponse = immediateResponse.toBuilder()
                                .cachedBody(selection.cachedBody())
                                .build();
                    }
                } else if (plan instanceof ResponsePlan.Fault fault) {
                    immediateResponse = fault.response();
                    faultTypeName = fault.type().name();
                } else if (plan instanceof ResponsePlan.Forwarded forwarded) {
                    responseStage = forwarded.response();
                }
            } else {
                ruleId = null;
                delayMs = 0;
                // 5. No match: determine whether to forward
                var forwarding = forwardingAction(request);
                if (request.getTrace().enabled()) {
                    request.getTrace().event("ROUTE", "ruleId", null, "mode", forwarding != null ? "FORWARD" : "UNMATCHED",
                            "endpoint", request.getEndpointValue() != null ? request.getEndpointValue() : request.getPath());
                }
                if (forwarding != null) {
                    request.getWorkContext().checkActive();
                    responseStage = forwarding.get();
                } else {
                    request.getWorkContext().checkActive();
                    immediateResponse = handleNoMatch(request);
                }
            }

            String finalRuleId = ruleId;
            long finalDelayMs = delayMs;
            ConditionMatcher.PreparedBody finalPreparedBody = preparedBody;
            String finalFaultTypeName = faultTypeName;
            String finalScenarioName = scenarioName;
            String finalScenarioFromState = scenarioFromState;
            String finalScenarioNewState = scenarioNewState;
            if (immediateResponse != null) {
                return CompletableFuture.completedFuture(completeResult(
                        request, startTime, candidates, finalPreparedBody,
                        matchResult, matchTimeMs, matchChainJson,
                        finalRuleId, finalDelayMs, immediateResponse,
                        finalFaultTypeName, finalScenarioName,
                        finalScenarioFromState, finalScenarioNewState, hasActiveListeners));
            }
            return CancellableStages.handle(responseStage, (response, error) -> {
                try (var work = request.getWorkContext().begin()) {
                    if (error != null) {
                        return pipelineError(request, startTime, unwrap(error));
                    }
                    try {
                        return completeResult(request, startTime, candidates, finalPreparedBody,
                                matchResult, matchTimeMs, matchChainJson,
                                finalRuleId, finalDelayMs, response,
                                finalFaultTypeName, finalScenarioName,
                                finalScenarioFromState, finalScenarioNewState, hasActiveListeners);
                    } catch (Exception e) {
                        return pipelineError(request, startTime, e);
                    }
                }
            });

        } catch (CancellationException cancelled) {
            return CompletableFuture.failedFuture(cancelled);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(pipelineError(request, startTime, e));
        }
    }

    private PipelineResult completeResult(MockRequest request,
                                          long startTime,
                                          List<T> candidates,
                                          ConditionMatcher.PreparedBody preparedBody,
                                          MatchResult<T> matchResult,
                                          int matchTimeMs,
                                          String matchChainJson,
                                          String ruleId,
                                          long delayMs,
                                          MockResponse response,
                                          String faultType,
                                          String scenarioName,
                                          String scenarioFromState,
                                          String scenarioToState,
                                          boolean hasActiveListeners) {
        request.getWorkContext().checkActive();
        int responseTimeMs = (int) (System.currentTimeMillis() - startTime);
        if (hasActiveListeners) {
            Integer proxyStatus = response.isForwarded() && response.getProxyError() == null
                    ? response.getStatus() : null;
            String logTargetHost = (matchResult.isMatched() || response.isForwarded())
                    ? request.getTargetHost() : null;

            Integer loggedResponseStatus = "CONNECTION_RESET".equals(faultType)
                    ? null : response.getStatus();
            publish(ServeEvent.builder()
                    .ruleId(ruleId).protocol(request.getProtocol())
                    .method(request.getMethod()).endpoint(request.getPath())
                    .matched(matchResult.isMatched()).responseTimeMs(responseTimeMs)
                    .clientIp(request.getClientIp()).matchChain(matchChainJson).targetHost(logTargetHost)
                    .forwarded(response.isForwarded()).forwardTarget(response.getForwardTarget())
                    .proxyStatus(proxyStatus).proxyError(response.getProxyError())
                    .responseStatus(loggedResponseStatus).matchTimeMs(matchTimeMs)
                    .requestBody(request.getBody())
                    .responseBody(response.getUtf8Body() == null ? response.getBody() : null)
                    .utf8ResponseBody(response.getUtf8Body())
                    .candidates(candidates).preparedBody(preparedBody)
                    .queryString(request.getQueryString()).headers(request.getHeaders())
                    .faultType(faultType).scenarioName(scenarioName)
                    .scenarioFromState(scenarioFromState).scenarioToState(scenarioToState)
                    .candidateCount(candidates != null ? candidates.size() : null)
                    .matchedByFallback(matchResult.isMatched() ? matchResult.isByFallback() : null)
                    .delayMs(matchResult.isMatched() ? (int) Math.min(delayMs, Integer.MAX_VALUE) : null)
                    .scenarioSkipped(MatchDescriptionBuilder.toScenarioSkippedJson(matchResult.getMatchChain()))
                    .diagnosticId(request.getTrace().id())
                    .build());
        }

        return PipelineResult.builder()
                .response(response)
                .ruleId(ruleId)
                .matched(matchResult.isMatched())
                .matchTimeMs(matchTimeMs)
                .responseTimeMs(responseTimeMs)
                .matchChainJson(matchChainJson)
                .matchChainJsonSupplier(matchChainJson != null ? null
                        : () -> MatchDescriptionBuilder.toMatchChainJson(
                                matchResult.getMatchChain(), matchResult.isMatched()))
                .delayMs(delayMs)
                .faultType(faultType)
                .scenarioName(scenarioName)
                .scenarioNewState(scenarioToState)
                .build();
    }

    private PipelineResult pipelineError(MockRequest request, long startTime, Throwable error) {
        if (error instanceof CancellationException cancelled) throw cancelled;
        if (error instanceof RegexStackCapacityException exhausted && request.getProtocol() == Protocol.JMS) {
            // Preserve the source listener's existing rollback policy for regex stack failures.
            throw exhausted;
        }
        request.getTrace().failure("PIPELINE_FAILED", error);
        if (!request.getTrace().enabled()) log.error("Pipeline execution error: {}", error.getMessage(), error);
        int responseTimeMs = (int) (System.currentTimeMillis() - startTime);
        boolean logUnavailable = error instanceof RequestLogUnavailableException;
        if (logUnavailable && request.getProtocol() == Protocol.JMS) {
            // A JMS listener must fail the delivery so Artemis retains/redelivers
            // it after durable request logging recovers. HTTP callers instead
            // receive the explicit 503 response below.
            throw (RequestLogUnavailableException) error;
        }
        MockResponse errorResponse = MockResponse.builder()
                .status(logUnavailable ? 503 : 500)
                .body(logUnavailable
                        ? "Request logging is temporarily unavailable"
                        : "Pipeline error: " + error.getMessage())
                .matched(false)
                .forwarded(false)
                .build();
        return PipelineResult.builder()
                .response(errorResponse)
                .matched(false)
                .matchTimeMs(0)
                .responseTimeMs(responseTimeMs)
                .delayMs(0)
                .build();
    }

    private static Throwable unwrap(Throwable error) {
        if (error instanceof CompletionException && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    // ==================== Delayed calculation ====================

    /**
     * Calculate actual delay time.
     * If maxDelayMs is set and is greater than delayMs, the value will be randomly selected within the range of [delayMs, maxDelayMs].
     */
    public static long calculateDelay(long delayMs, Long maxDelayMs) {
        if (maxDelayMs != null && maxDelayMs > delayMs) {
            return ThreadLocalRandom.current().nextLong(delayMs, maxDelayMs + 1);
        }
        return delayMs;
    }

    /**
     * Apply the rule Scenario state transfer and return the actual transfer result.
     * When no new status is set, the current status is still returned for request record presentation.
     */
    public ScenarioTransition advanceScenarioState(T rule) {
        if (rule.getScenarioName() == null || rule.getScenarioName().isBlank()) {
            return null;
        }
        String currentState = scenarioService.getCurrentState(rule.getScenarioName());
        if (rule.getNewScenarioState() == null || rule.getNewScenarioState().isBlank()) {
            return new ScenarioTransition(rule.getScenarioName(), currentState, null, false);
        }
        String expectedState = rule.getRequiredScenarioState();
        if (expectedState == null || expectedState.isBlank()) {
            expectedState = currentState;
        }
        boolean advanced = scenarioService.advanceState(
                rule.getScenarioName(), expectedState, rule.getNewScenarioState());
        return new ScenarioTransition(rule.getScenarioName(), currentState,
                advanced ? rule.getNewScenarioState() : null, advanced);
    }

    public record ScenarioTransition(String name, String fromState, String toState, boolean advanced) {}

    // ==================== Shared matching logic ====================

    /**
     * Shared matching logic: select rules in order (see {@link RuleSelector}), and record the matching chain.
     * <p>
     * Match priority:
     * <ol>
     *   <li>Scenario The rules with inconsistent status are ignored and recorded in the matching chain</li>
     *   <li>is conditional and the condition matches successfully → Select  immediately</li>
     *   <li>Neither  is true → Select an unconditional rule based on {@link #fallbackPolicy()}, or there is no matching</li>
     * </ol>
     */
    public MatchResult<T> matchRule(List<T> candidates,
                                    ConditionMatcher.PreparedBody prepared,
                                    String queryString,
                                    Map<String, String> headers) {
        List<MatchChainEntry> chain = new ArrayList<>();
        RuleCandidates<T> bound = boundCandidates(candidates);
        T matched;
        boolean conditionMatched;
        com.echo.service.ResponseRevision revision = null;
        if (bound != null) {
            RuleSelector.Selection<RuleCandidates.Entry<T>> selection =
                    RuleSelector.select(
                            bound.entries(),
                            fallbackPolicy(),
                            boundRuleTraits,
                            entry -> passesScenarioGate(entry.rule(), chain),
                            entry -> conditionsMatch(entry, prepared, queryString, headers));
            matched = selection.selected() == null ? null : selection.selected().rule();
            revision =
                    selection.selected() == null ? null : selection.selected().responseRevision();
            conditionMatched = selection.conditionMatched();
        } else {
            // Tools and direct callers retain the existing string-based route.
            RuleSelector.Selection<T> selection =
                    RuleSelector.select(
                            candidates,
                            fallbackPolicy(),
                            ruleTraits,
                            rule -> passesScenarioGate(rule, chain),
                            rule -> conditionsMatch(rule, prepared, queryString, headers));
            matched = selection.selected();
            conditionMatched = selection.conditionMatched();
        }
        if (matched != null) {
            chain.add(createMatchChainEntry(matched, "match"));
        }
        return new MatchResult<>(matched, chain, matched != null && !conditionMatched, revision);
    }

    /** Select unconditional rules when no conditional rule matches; JMS overrides this to prefer exact queues before wildcards. */
    protected RuleSelector.FallbackPolicy fallbackPolicy() {
        return RuleSelector.FallbackPolicy.FIRST_UNCONDITIONAL;
    }

    /** Wildcard rule; relevant only to {@link RuleSelector.FallbackPolicy#EXACT_BEFORE_WILDCARD}. */
    protected boolean isWildcard(T rule) {
        return false;
    }

    private final RuleSelector.Traits<T> ruleTraits = new RuleSelector.Traits<>() {
        @Override
        public boolean enabled(T rule) {
            return !Boolean.FALSE.equals(rule.getEnabled());
        }

        @Override
        public boolean unconditional(T rule) {
            return !hasCondition(rule);
        }

        @Override
        public boolean wildcard(T rule) {
            return isWildcard(rule);
        }
    };

    private final RuleSelector.Traits<RuleCandidates.Entry<T>> boundRuleTraits =
            new RuleSelector.Traits<>() {
                @Override
                public boolean enabled(RuleCandidates.Entry<T> entry) {
                    return ruleTraits.enabled(entry.rule());
                }

                @Override
                public boolean unconditional(RuleCandidates.Entry<T> entry) {
                    return ruleTraits.unconditional(entry.rule());
                }

                @Override
                public boolean wildcard(RuleCandidates.Entry<T> entry) {
                    return ruleTraits.wildcard(entry.rule());
                }
            };

    @SuppressWarnings("unchecked")
    private RuleCandidates<T> boundCandidates(List<T> candidates) {
        return candidates instanceof RuleCandidates<?> ? (RuleCandidates<T>) candidates : null;
    }

    /** When the Scenario status does not match, it is recorded in the matching chain and returns false. */
    private boolean passesScenarioGate(T rule, List<MatchChainEntry> chain) {
        if (rule.getScenarioName() == null || rule.getScenarioName().isBlank()
                || rule.getRequiredScenarioState() == null || rule.getRequiredScenarioState().isBlank()) {
            return true;
        }
        String currentState = scenarioService.getCurrentState(rule.getScenarioName());
        if (rule.getRequiredScenarioState().equals(currentState)) {
            return true;
        }
        chain.add(new MatchChainEntry(
                rule.getId(), MatchDescriptionBuilder.SCENARIO_STATE_MISMATCH,
                null, rule.getDescription(), null,
                null,
                "scenario: " + rule.getScenarioName()
                        + " (required: " + rule.getRequiredScenarioState()
                        + ", current: " + currentState + ")",
                false));
        return false;
    }

    private boolean conditionsMatch(T rule, ConditionMatcher.PreparedBody prepared,
                                    String queryString, Map<String, String> headers) {
        ConditionSet conditions = extractConditions(rule);
        if (conditions.getMatchSpec() != null) {
            return conditionMatcher.matchesPrepared(conditions.getMatchSpec(), null, null, null,
                    prepared, queryString, headers);
        }
        return conditionMatcher.matchesPrepared(
                conditions.getBodyCondition(),
                conditions.getQueryCondition(),
                conditions.getHeaderCondition(),
                prepared, queryString, headers);
    }

    private boolean conditionsMatch(
            RuleCandidates.Entry<T> entry,
            ConditionMatcher.PreparedBody prepared,
            String queryString,
            Map<String, String> headers) {
        if (entry.conditions() == null)
            return conditionsMatch(entry.rule(), prepared, queryString, headers);
        ConditionMatcher.RuleConditions resolved =
                resolveMatchConditions(entry.rule(), entry.conditions());
        return resolved == null
                ? conditionsMatch(entry.rule(), prepared, queryString, headers)
                : conditionMatcher.matchesPrepared(resolved, prepared, queryString, headers);
    }

    /**
     * Prepare body according to the requirements of the candidate rule conditions (§4.5): do not parse body when there is no condition to read; XML only scans once and does not create DOM when the conditions can be streamed;
     * Other situations will be parsed as usual. HTTP and JMS use the same set of rules.
     */
    public ConditionMatcher.PreparedBody prepareBodyForMatching(MockRequest request, List<T> candidates) {
        if (candidateListsAreStable()) {
            // The requirement for merging 2,000 rules is about 0.7 ms; the candidate list comes from rule snapshots and object fixes, so it is cached by object
            return conditionMatcher.prepareBody(request.getBody(),
                    bodyRequirementsByCandidates.get(candidates, this::bodyRequirementsOf));
        }
        return prepareBody(request.getBody(), candidates);
    }

    /**
     * Whether the candidate list comes from the rule snapshot and is the same object during the snapshot existence (queue of JMS and the bucket list).
     * If yes, the merged body needs to be cached according to the list object; the candidate list of HTTP will be re-screened each time according to path and will not be cached.
     */
    protected boolean candidateListsAreStable() {
        return false;
    }

    /** The list object itself is key (weakKeys is compared with identity), and the snapshot is discarded and recycled together with the list. */
    private final Cache<List<?>, BodyRequirements> bodyRequirementsByCandidates =
            Caffeine.newBuilder().weakKeys().build();

    private BodyRequirements bodyRequirementsOf(List<?> candidates) {
        List<BodyRequirements> requirements = new ArrayList<>();
        for (ConditionMatcher.RuleConditions conditions : bodyConditionsOf(castCandidates(candidates))) {
            requirements.add(conditions.bodyRequirements());
        }
        return BodyRequirements.merge(requirements);
    }

    @SuppressWarnings("unchecked")
    private List<T> castCandidates(List<?> candidates) {
        return (List<T>) candidates;
    }

    private ConditionMatcher.PreparedBody prepareBody(String body, List<T> candidates) {
        List<ConditionMatcher.RuleConditions> conditions = bodyConditionsOf(candidates);
        return conditions.isEmpty() ? ConditionMatcher.PreparedBody.rawOnly(body)
                : conditionMatcher.prepareBody(body, conditions);
    }

    /** Can read the enabling rule condition of body; rules with only query/header conditions do not need to query requirements. */
    private List<ConditionMatcher.RuleConditions> bodyConditionsOf(List<T> candidates) {
        List<ConditionMatcher.RuleConditions> conditions = null;
        RuleCandidates<T> bound = boundCandidates(candidates);
        int index = 0;
        for (T rule : candidates) {
            int candidateIndex = index++;
            if (Boolean.FALSE.equals(rule.getEnabled())) {
                continue;
            }
            ConditionMatcher.RuleConditions reusable =
                    bound == null ? null : bound.entry(candidateIndex).conditions();
            conditions = collectBodyConditions(conditions, rule, reusable);
        }
        return conditions == null ? List.of() : conditions;
    }

    /** Compatibility route for custom pipelines that expose conditions as a value object. */
    protected ConditionMatcher.RuleConditions resolveMatchConditions(
            T rule, ConditionMatcher.RuleConditions reusable) {
        ConditionSet set = extractConditions(rule);
        return resolveMatchConditions(
                reusable,
                set.getMatchSpec(),
                set.getBodyCondition(),
                set.getQueryCondition(),
                set.getHeaderCondition());
    }

    /** Verify the snapshot handle against current fields before reusing compiled conditions. */
    protected final ConditionMatcher.RuleConditions resolveMatchConditions(
            ConditionMatcher.RuleConditions reusable,
            String matchSpec,
            String body,
            String query,
            String header) {
        // A non-null spec takes precedence during matching, including a blank spec.
        return matchSpec != null
                ? conditionMatcher.conditions(reusable, matchSpec, null, null, null)
                : conditionMatcher.conditions(reusable, null, body, query, header);
    }

    /** Preserve the original collection semantics for custom pipelines and direct tools. */
    protected List<ConditionMatcher.RuleConditions> collectBodyConditions(
            List<ConditionMatcher.RuleConditions> collected,
            T rule,
            ConditionMatcher.RuleConditions reusable) {
        ConditionSet set = extractConditions(rule);
        return collectBodyConditions(
                collected,
                reusable,
                set.getMatchSpec(),
                set.getBodyCondition(),
                set.getQueryCondition(),
                set.getHeaderCondition());
    }

    protected final List<ConditionMatcher.RuleConditions> collectBodyConditions(
            List<ConditionMatcher.RuleConditions> collected,
            ConditionMatcher.RuleConditions reusable,
            String matchSpec,
            String body,
            String query,
            String header) {
        // Preparation retains legacy fields even for a blank spec, as before.
        if ((body == null || body.isBlank()) && matchSpec == null) {
            return collected;
        }
        if (collected == null) {
            collected = new ArrayList<>();
        }
        ConditionMatcher.RuleConditions resolved =
                reusable == null
                        ? null
                        : conditionMatcher.conditions(reusable, matchSpec, body, query, header);
        collected.add(
                resolved != null
                        ? resolved
                        : conditionMatcher.conditions(matchSpec, body, query, header));
        return collected;
    }

    // ==================== Shared implementation methods ====================

    /**
     * Query the response content from the Response table
     */
    /** The response content of the rule includes template rendering; no additional processing is performed when there is no template syntax. */
    protected String ruleResponseBody(T rule, MockRequest request) {
        String body = resolveResponseBody(rule.getResponseId());
        return ResponseTemplateService.renderIfTemplate(templateService, body, request::templateContext);
    }

    protected String resolveResponseBody(Long responseId) {
        if (responseId == null) {
            return "";
        }
        return ruleService.findResponseBodyById(responseId).orElse("");
    }

    /**
     * Execution delay (synchronous Thread.sleep, for use by JMS pipeline)
     */
    protected void applyDelay(long delayMs) {
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                log.warn("Delay interrupted: {}ms", delayMs);
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Give the processing result to listener (the request record is critical, and upload it when it fails). */
    protected void publish(ServeEvent event) {
        serveEvents.dispatch(event);
    }

    protected boolean requiresFullResponseBody() {
        return serveEvents.requiresFullResponseBody();
    }

    // ==================== Responder ====================

    /**
     * Select the applicable responder in order; the default is fault injection → hit rule forwarding → mock.
     * Subclasses can override {@link #responders()} to add protocol-specific responders.
     */
    private Responder<T> responderFor(T rule, MockRequest request) {
        for (Responder<T> responder : responders()) {
            if (responder.appliesTo(rule, request)) {
                return responder;
            }
        }
        throw new IllegalStateException("No responder applies to rule " + rule.getId());
    }

    protected List<Responder<T>> responders() {
        return responders;
    }

    private static boolean hasFault(BaseRule rule) {
        return rule.getFaultType() != null && rule.getFaultType() != FaultType.NONE;
    }

    /** Fault injection: EMPTY_RESPONSE nulled back body; CONNECTION_RESET is closed by protocol on writeback. */
    private final class FaultResponder implements Responder<T> {
        @Override
        public boolean requiresResponseBody() {
            return true;
        }

        @Override
        public String mode() {
            return "FAULT";
        }

        @Override
        public boolean appliesTo(T rule, MockRequest request) {
            return hasFault(rule);
        }

        @Override
        public ResponsePlan respond(T rule, MockRequest request) {
            return respondWithBody(rule, request, resolveResponseBody(rule.getResponseId()));
        }

        @Override
        public ResponsePlan respondWithBody(T rule, MockRequest request, String rawBody) {
            MockResponse response =
                    buildResponse(
                            rule,
                            request,
                            ResponseTemplateService.renderIfTemplate(
                                    templateService, rawBody, request::templateContext));
            if (rule.getFaultType() == FaultType.EMPTY_RESPONSE) {
                response = MockResponse.builder()
                        .status(response.getStatus())
                        .body("")
                        .matched(true)
                        .forwarded(false)
                        .build();
            }
            return new ResponsePlan.Fault(rule.getFaultType(), response);
        }
    }

    /** The rule action is forwarding (see {@link #shouldForwardMatchedRule}). */
    private final class ForwardResponder implements Responder<T> {
        @Override
        public String mode() {
            return "FORWARD";
        }

        @Override
        public boolean appliesTo(T rule, MockRequest request) {
            return shouldForwardMatchedRule(rule, request);
        }

        @Override
        public ResponsePlan respond(T rule, MockRequest request) {
            return new ResponsePlan.Forwarded(forwardMatchedRuleAsync(rule, request));
        }
    }

    /** Return the response content set by the rules (the template has been rendered in the shared step, see {@link #buildResponse} for protocol-specific parts). */
    private final class MockResponder implements Responder<T> {
        @Override
        public boolean requiresResponseBody() {
            return true;
        }

        @Override
        public String mode() {
            return "MOCK";
        }

        @Override
        public boolean appliesTo(T rule, MockRequest request) {
            return true;
        }

        @Override
        public ResponsePlan respond(T rule, MockRequest request) {
            return respondWithBody(rule, request, resolveResponseBody(rule.getResponseId()));
        }

        @Override
        public ResponsePlan respondWithBody(T rule, MockRequest request, String rawBody) {
            return new ResponsePlan.Content(
                    buildResponse(
                            rule,
                            request,
                            ResponseTemplateService.renderIfTemplate(
                                    templateService, rawBody, request::templateContext)));
        }
    }

    // ==================== Abstract methods: implemented by subclasses ====================

    /** Query candidate rules */
    protected abstract List<T> findCandidateRules(MockRequest request);

    /** Constructing response (protocol-specific logic; responseBody template rendering completed) */
    protected abstract MockResponse buildResponse(T rule, MockRequest request, String responseBody);

    /** Perform forwarding */
    protected abstract MockResponse forward(MockRequest request);

    /**
     * Asynchronous forwarding hook. Protocols that do not override it keep their existing synchronous behavior.
     */
    protected CompletionStage<MockResponse> forwardAsync(MockRequest request) {
        return CompletableFuture.completedFuture(forward(request));
    }

    /** Determine whether it should be forwarded */
    protected abstract boolean shouldForward(MockRequest request);

    /** Resolve the routing decision once; protocol adapters may capture the selected target. */
    protected java.util.function.Supplier<CompletionStage<MockResponse>> forwardingAction(MockRequest request) {
        return shouldForward(request) ? () -> forwardAsync(request) : null;
    }

    /** Handling no match situation */
    protected abstract MockResponse handleNoMatch(MockRequest request);

    /** Determine whether the rule is conditional */
    protected abstract boolean hasCondition(T rule);

    /** Extract condition set of rules */
    protected abstract ConditionSet extractConditions(T rule);

    /** Creating match chain entries */
    protected abstract MatchChainEntry createMatchChainEntry(T rule, String reason);

    /** Explicit matched-rule forwarding hook; disabled for all existing rules by default. */
    protected boolean shouldForwardMatchedRule(T rule, MockRequest request) {
        return false;
    }

    protected MockResponse forwardMatchedRule(T rule, MockRequest request) {
        throw new UnsupportedOperationException("Matched-rule forwarding is not supported");
    }

    /**
     * Asynchronous hit rule forward hook. The default is to delegate the original synchronization implementation.
     */
    protected CompletionStage<MockResponse> forwardMatchedRuleAsync(T rule, MockRequest request) {
        return CompletableFuture.completedFuture(forwardMatchedRule(rule, request));
    }
}
