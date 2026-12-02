package com.echo.pipeline;

import lombok.Builder;
import lombok.Getter;

/**
 * Pipeline execution result Value Object
 * <p>
 * Encapsulates the complete result of pipeline execution for use by Controller / Listener.
 * Contains response content, matching information, timing data and delay settings.
 */
@Getter
@Builder
public class PipelineResult {

    /** Response content */
    private final MockResponse response;

    /** Matched rule ID */
    private final String ruleId;

    /** Whether the match is successful */
    private final boolean matched;

    /** Matching time (milliseconds) */
    private final int matchTimeMs;

    /** Response time (milliseconds) */
    private final int responseTimeMs;

    /** Matching chain JSON (computed eagerly when logging is active, or lazily on demand) */
    private final String matchChainJson;

    /** Optional lazy supplier when matchChainJson was deferred on the hot path */
    private final java.util.function.Supplier<String> matchChainJsonSupplier;

    public String getMatchChainJson() {
        if (matchChainJson != null) {
            return matchChainJson;
        }
        return matchChainJsonSupplier != null ? matchChainJsonSupplier.get() : null;
    }

    /** Delay time (milliseconds) */
    private final long delayMs;

    /** Fault injection type (null means NONE) */
    private final String faultType;

    /** Scenario name (recorded during state transfer, optional) */
    private final String scenarioName;

    /** Scenario New status after transfer (optional) */
    private final String scenarioNewState;
}
