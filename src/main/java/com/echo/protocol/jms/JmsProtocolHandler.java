package com.echo.protocol.jms;

import com.echo.config.CacheConfig;
import com.echo.dto.RuleDto;
import com.echo.entity.BaseRule;
import com.echo.entity.FaultType;
import com.echo.entity.JmsRule;
import com.echo.entity.JmsForwardTargetMode;
import com.echo.entity.JmsRuleAction;
import com.echo.entity.Protocol;
import com.echo.entity.Response;
import com.echo.jms.JmsConnectionManager;
import com.echo.protocol.AbstractProtocolHandler;
import com.echo.protocol.ProtocolDescriptor;
import com.echo.repository.JmsRuleRepository;
import com.echo.service.MatchSpecs;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * JMS protocol processor
 */
@Component
@ConditionalOnProperty(name = "echo.jms.enabled", havingValue = "true")
public class JmsProtocolHandler extends AbstractProtocolHandler {

    private final JmsRuleRepository repository;
    private final Optional<JmsConnectionManager> jmsConnectionManager;

    @Autowired
    public JmsProtocolHandler(JmsRuleRepository repository, 
                              @Autowired(required = false) JmsConnectionManager jmsConnectionManager) {
        this.repository = repository;
        this.jmsConnectionManager = Optional.ofNullable(jmsConnectionManager);
    }

    public static final ProtocolDescriptor DESCRIPTOR = new ProtocolDescriptor(
            Protocol.JMS, JmsRule.class, CacheConfig.JMS_RULES_CACHE, List.of(
            "id", "queueName", "description", "tags", "bodyCondition", "matchSpec"),
            JmsRuleAction.MOCK, JmsRuleAction.FORWARD, Set.of("body"));

    @Override
    public Protocol getProtocol() {
        return Protocol.JMS;
    }

    @Override
    public ProtocolDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public RuleDto toDto(BaseRule rule, Response response, boolean includeBody) {
        JmsRule r = (JmsRule) rule;
        var builder = RuleDto.builder()
                .id(r.getId())
                .version(r.getVersion())
                .protocol(Protocol.JMS)
                .matchKey(r.getQueueName())
                .bodyCondition(r.getBodyCondition())
                .matchSpec(MatchSpecs.read(r.getMatchSpec()).orElse(null))
                .advancedMatch(r.getMatchSpec() != null)
                .priority(r.getPriority())
                .description(r.getDescription())
                .enabled(r.getEnabled())
                .isProtected(r.getIsProtected())
                .tags(r.getTags())
                .createdAt(r.getCreatedAt())
                .updatedAt(r.getUpdatedAt())
                .createdBy(r.getCreatedBy())
                .updatedBy(r.getUpdatedBy())
                .extendedAt(r.getExtendedAt())
                .condition(r.getCondition())
                .responseId(r.getResponseId())
                .delayMs(r.getDelayMs())
                .maxDelayMs(r.getMaxDelayMs())
                .action((r.getAction() != null ? r.getAction() : JmsRuleAction.MOCK).name())
                .forwardTargetMode((r.getForwardTargetMode() != null
                        ? r.getForwardTargetMode() : JmsForwardTargetMode.DEFAULT_CONNECTION).name())
                .jmsTargetConnectionId(r.getJmsTargetConnectionId())
                .faultType(r.getFaultType() != null ? r.getFaultType().name() : "NONE")
                .scenarioName(r.getScenarioName())
                .requiredScenarioState(r.getRequiredScenarioState())
                .newScenarioState(r.getNewScenarioState());
        if (includeBody && response != null) {
            builder.responseBody(response.getBody());
        }
        return builder.build();
    }

    @Override
    public BaseRule fromDto(RuleDto dto) {
        return JmsRule.builder()
                .id(dto.getId())
                .version(dto.getVersion())
                .queueName(dto.getMatchKey())
                .bodyCondition(dto.getBodyCondition())
                .matchSpec(MatchSpecs.toStored(dto.getMatchSpec()))
                .priority(dto.getPriority() != null ? dto.getPriority() : 0)
                .description(dto.getDescription() != null && !dto.getDescription().isBlank() ? dto.getDescription() : generateRuleDescription(dto))
                .enabled(dto.getEnabled() != null ? dto.getEnabled() : true)
                .isProtected(dto.getIsProtected() != null ? dto.getIsProtected() : false)
                .tags(dto.getTags())
                .responseId(dto.getResponseId())
                .delayMs(dto.getDelayMs() != null ? dto.getDelayMs() : 0L)
                .maxDelayMs(dto.getMaxDelayMs())
                .action(parseAction(dto.getAction()))
                .forwardTargetMode(parseForwardTargetMode(dto.getForwardTargetMode()))
                .jmsTargetConnectionId(dto.getJmsTargetConnectionId())
                .faultType(parseFaultType(dto.getFaultType()))
                .scenarioName(dto.getScenarioName())
                .requiredScenarioState(dto.getRequiredScenarioState())
                .newScenarioState(dto.getNewScenarioState())
                .createdAt(dto.getCreatedAt()) // Retain build time
                .build();
    }

    @Override
    public List<JmsRule> findAllRules() {
        return repository.findAll();
    }

    @Override
    public Optional<JmsRule> findById(String id) {
        return repository.findById(id);
    }

    @Override
    public List<JmsRule> findAllByIds(List<String> ids) {
        return repository.findAllById(ids);
    }


    @Override
    public BaseRule save(BaseRule rule) {
        // Flush immediately: even within an outer transaction, the returned rule must carry its new version.
        return repository.saveAndFlush((JmsRule) rule);
    }

    @Override
    public void deleteById(String id) {
        repository.deleteById(id);
    }

    @Override
    public int deleteByIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        return repository.deleteByIds(ids);
    }

    /**
     * Query JMS rules, including the wildcard fallback.
     */
    public List<JmsRule> findWithFallback(String queueName) {
        return repository.findByQueueNameOrWildcard(queueName);
    }

    @Override
    public int deleteAll() {
        int count = (int) repository.count();
        repository.deleteAll();
        return count;
    }

    @Override
    public long count() {
        return repository.count();
    }

    @Override
    public int deleteExpiredRules(LocalDateTime cutoff) {
        return repository.deleteExpiredRules(cutoff, false);
    }

    @Override
    public List<Object[]> countGroupByResponseId() {
        return repository.countGroupByResponseId();
    }

    @Override
    public int deleteByResponseId(Long responseId) {
        return repository.deleteByResponseId(responseId);
    }

    @Override
    public int deleteByResponseIds(List<Long> responseIds) {
        if (responseIds == null || responseIds.isEmpty()) {
            return 0;
        }
        return repository.deleteByResponseIds(responseIds);
    }

    @Override
    public List<JmsRule> findByResponseId(Long responseId) {
        return repository.findByResponseId(responseId);
    }

    @Override
    public long countOrphanRules() {
        return repository.countOrphanRules();
    }

    @Override
    public int updateEnabled(List<String> ids, boolean enabled, LocalDateTime updatedAt, String updatedBy) {
        return repository.updateEnabledByIds(ids, enabled, updatedAt, updatedBy);
    }

    @Override
    public int updateProtected(List<String> ids, boolean isProtected, LocalDateTime updatedAt, String updatedBy) {
        return repository.updateProtectedByIds(ids, isProtected, updatedAt, updatedBy);
    }

    @Override
    public int extendRules(List<String> ids, LocalDateTime extendedAt, String updatedBy) {
        return repository.extendByIds(ids, extendedAt, extendedAt, updatedBy);
    }

    @Override
    public String generateDescription(RuleDto dto) {
        return "JMS: " + (dto.getMatchKey() != null ? dto.getMatchKey() : "規則");
    }

    @Override
    public List<String> findIdsByTagPattern(String pattern) {
        return repository.findIdsByTagPattern(pattern);
    }

    private FaultType parseFaultType(String value) {
        if (value == null || value.isBlank()) {
            return FaultType.NONE;
        }
        try {
            return FaultType.valueOf(value);
        } catch (IllegalArgumentException e) {
            return FaultType.NONE;
        }
    }

    private JmsRuleAction parseAction(String value) {
        if (value == null || value.isBlank()) return JmsRuleAction.MOCK;
        try {
            return JmsRuleAction.valueOf(value);
        } catch (IllegalArgumentException e) {
            return JmsRuleAction.MOCK;
        }
    }

    private JmsForwardTargetMode parseForwardTargetMode(String value) {
        if (value == null || value.isBlank()) return JmsForwardTargetMode.DEFAULT_CONNECTION;
        try {
            return JmsForwardTargetMode.valueOf(value);
        } catch (IllegalArgumentException e) {
            return JmsForwardTargetMode.DEFAULT_CONNECTION;
        }
    }

    private String generateRuleDescription(RuleDto dto) {
        StringBuilder sb = new StringBuilder();
        sb.append("JMS ").append(dto.getMatchKey() != null ? dto.getMatchKey() : "QUEUE");
        int condCount = MatchSpecs.conditionCount(dto.getMatchSpec());
        if (dto.getBodyCondition() != null && !dto.getBodyCondition().isBlank()) {
            condCount += dto.getBodyCondition().split(";").length;
        }
        if (condCount > 0) {
            sb.append(" [").append(condCount).append(condCount == 1 ? " condition" : " conditions").append("]");
        }
        return sb.toString();
    }

    @Override
    public Map<String, Object> testRule(BaseRule rule, Map<String, Object> request) {
        JmsRule jmsRule = (JmsRule) rule;
        if (jmsConnectionManager.isEmpty() || jmsConnectionManager.get().getJmsTemplate() == null) {
            return Map.of("status", 503, "body", "JMS not connected", "elapsed", 0);
        }
        
        long start = System.currentTimeMillis();
        try {
            String body = (String) request.getOrDefault("body", "");
            int timeout = ((Number) request.getOrDefault("timeout", 30)).intValue();
            
            var jms = jmsConnectionManager.get();
            // Per-request settings must not mutate the template shared by concurrent callers.
            var jmsTemplate = new JmsTemplate(Objects.requireNonNull(
                    jms.getJmsTemplate().getConnectionFactory(), "JMS ConnectionFactory not available"));
            jmsTemplate.setReceiveTimeout(timeout * 1000L);
            
            String queueName = jmsRule.getQueueName().equals("*") ? "ECHO.REQUEST" : jmsRule.getQueueName();
            
            jakarta.jms.Message response = jmsTemplate.sendAndReceive(queueName, 
                session -> session.createTextMessage(body));
            
            String responseBody = response instanceof jakarta.jms.TextMessage tm ? tm.getText() : "(no reply)";
            long elapsed = System.currentTimeMillis() - start;
            
            return Map.of("status", 200, "body", responseBody, "elapsed", elapsed);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            return Map.of("status", 500, "body", "Error: " + e.getMessage(), "elapsed", elapsed);
        }
    }
}
