package com.echo.perf;

import com.echo.controller.ResponseController;
import com.echo.controller.RuleController;
import com.echo.dto.HttpTargetConnectionRequest;
import com.echo.dto.RuleDto;
import com.echo.entity.HttpRule;
import com.echo.entity.HttpRuleAction;
import com.echo.entity.HttpTargetConnection;
import com.echo.entity.Response;
import com.echo.entity.Scenario;
import com.echo.pipeline.HttpMockPipeline;
import com.echo.pipeline.MockRequest;
import com.echo.pipeline.MockResponse;
import com.echo.repository.HttpRuleRepository;
import com.echo.repository.HttpTargetConnectionRepository;
import com.echo.repository.JmsRuleRepository;
import com.echo.repository.ResponseRepository;
import com.echo.repository.ScenarioRepository;
import com.echo.service.HttpForwardOverrides;
import com.echo.service.HttpTargetConnectionService;
import com.echo.service.ResponseTemplateService;
import com.echo.service.RuleEditService;
import com.echo.service.ScenarioService;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "echo.jms.enabled=false",
        "echo.cleanup.enabled=false",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@ActiveProfiles("test")
class PerformanceBenchmarkAndStabilityTest {

    @Autowired RuleEditService ruleEditService;
    @Autowired RuleController ruleController;
    @Autowired ResponseController responseController;
    @Autowired HttpTargetConnectionService httpTargetConnectionService;
    @Autowired ScenarioService scenarioService;
    @Autowired ResponseTemplateService responseTemplateService;
    @Autowired HttpMockPipeline httpMockPipeline;
    @Autowired HttpRuleRepository httpRuleRepository;
    @Autowired JmsRuleRepository jmsRuleRepository;
    @Autowired ResponseRepository responseRepository;
    @Autowired HttpTargetConnectionRepository httpTargetConnectionRepository;
    @Autowired ScenarioRepository scenarioRepository;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired PlatformTransactionManager transactionManager;

    @AfterEach
    void cleanup() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            httpRuleRepository.deleteAllInBatch();
            jmsRuleRepository.deleteAllInBatch();
            responseRepository.deleteAllInBatch();
            httpTargetConnectionRepository.deleteAllInBatch();
            scenarioRepository.deleteAllInBatch();
        });
    }

    private Statistics stats() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        return statistics;
    }

    private record SeededRules(List<String> ruleIds, List<Long> responseIds) {}

    private SeededRules seedHttpRulesWithResponses(int count) {
        List<String> ruleIds = new ArrayList<>(count);
        List<Long> responseIds = new ArrayList<>(count);
        String body = "{\"status\":\"ok\",\"payload\":\"" + "x".repeat(512) + "\"}";
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (int i = 0; i < count; i++) {
                Response resp = responseRepository.save(Response.builder()
                        .description("perf-resp-" + i)
                        .body(body)
                        .contentType("application/json")
                        .build());
                responseIds.add(resp.getId());
                String id = "perf-rule-" + String.format("%04d", i);
                httpRuleRepository.save(HttpRule.builder()
                        .id(id)
                        .targetHost("perf.example.com")
                        .matchKey("/api/perf/" + i)
                        .method("GET")
                        .action(HttpRuleAction.MOCK)
                        .httpStatus(200)
                        .httpHeaders("{\"X-Custom\":\"v1\",\"X-Trace\":\"abc\",\"Cache-Control\":\"no-store\"}")
                        .responseId(resp.getId())
                        .enabled(true)
                        .build());
                ruleIds.add(id);
            }
        });
        return new SeededRules(ruleIds, responseIds);
    }

    @Test
    void benchmarkDatabaseQueriesAndBatchOperations() {
        // 1. Export all (200 rules) & Export subset (10 of 200 rules)
        SeededRules seeded = seedHttpRulesWithResponses(200);

        Statistics s = stats();
        long t0 = System.nanoTime();
        List<RuleDto> exportedAll = ruleEditService.findExportDtos(null);
        long exportAllMs = (System.nanoTime() - t0) / 1_000_000;
        long exportAllSql = s.getPrepareStatementCount();
        assertThat(exportedAll).hasSize(200);
        assertThat(exportAllSql).as("export all 200 rules must not trigger N+1").isLessThanOrEqualTo(10);
        System.out.printf("[PERF] export_all_200: sql=%d, ms=%d%n", exportAllSql, exportAllMs);

        s.clear();
        t0 = System.nanoTime();
        List<RuleDto> exportedSubset = ruleEditService.findExportDtos(seeded.ruleIds().subList(0, 10));
        long exportSubsetMs = (System.nanoTime() - t0) / 1_000_000;
        long exportSubsetSql = s.getPrepareStatementCount();
        assertThat(exportedSubset).hasSize(10);
        assertThat(exportSubsetSql).as("export subset 10 rules must not trigger N+1").isLessThanOrEqualTo(10);
        System.out.printf("[PERF] export_subset_10_of_200: sql=%d, ms=%d%n", exportSubsetSql, exportSubsetMs);

        // 2. Batch delete 100 rules
        List<String> first100Rules = seeded.ruleIds().subList(0, 100);
        s.clear();
        t0 = System.nanoTime();
        ruleController.deleteRules(first100Rules);
        long deleteRulesMs = (System.nanoTime() - t0) / 1_000_000;
        long deleteRulesSql = s.getPrepareStatementCount();
        assertThat(httpRuleRepository.count()).isEqualTo(100);
        assertThat(deleteRulesSql).as("batch delete 100 rules must use bulk DELETE").isLessThanOrEqualTo(4);
        System.out.printf("[PERF] batch_delete_100_rules: sql=%d, ms=%d%n", deleteRulesSql, deleteRulesMs);

        // 3. Batch delete 100 responses (with 100 remaining linked rules)
        List<Long> second100Responses = seeded.responseIds().subList(100, 200);
        s.clear();
        t0 = System.nanoTime();
        responseController.deleteResponses(second100Responses);
        long deleteRespMs = (System.nanoTime() - t0) / 1_000_000;
        long deleteRespSql = s.getPrepareStatementCount();
        assertThat(httpRuleRepository.count()).isZero();
        assertThat(deleteRespSql).as("batch delete 100 responses must use bulk DELETE").isLessThanOrEqualTo(4);
        System.out.printf("[PERF] batch_delete_100_responses: sql=%d, ms=%d%n", deleteRespSql, deleteRespMs);

        // 4. HttpTargetConnection clearDefaultConnections (30 connections)
        List<Long> connIds = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            var dto = httpTargetConnectionService.create(new HttpTargetConnectionRequest(
                    null, "conn-" + i, "https://upstream-" + i + ".example.com", "NONE",
                    null, null, false, 5, 10, true, true, i == 0));
            connIds.add(dto.id());
        }
        s.clear();
        t0 = System.nanoTime();
        httpTargetConnectionService.setDefault(connIds.get(29));
        long setDefaultMs = (System.nanoTime() - t0) / 1_000_000;
        long setDefaultSql = s.getPrepareStatementCount();
        assertThat(setDefaultSql).as("setDefault must use targeted default query").isLessThanOrEqualTo(5);
        System.out.printf("[PERF] http_conn_set_default_of_30: sql=%d, ms=%d%n", setDefaultSql, setDefaultMs);

        // 5. ScenarioService resetAll & deleteOrphans (100 scenarios)
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (int i = 0; i < 100; i++) {
                scenarioRepository.save(Scenario.builder()
                        .scenarioName("sc-" + i)
                        .currentState("Step2")
                        .build());
            }
        });
        s.clear();
        t0 = System.nanoTime();
        scenarioService.resetAll();
        long resetAllMs = (System.nanoTime() - t0) / 1_000_000;
        long resetAllSql = s.getPrepareStatementCount();
        assertThat(resetAllSql).as("scenario resetAll must use single bulk UPDATE").isLessThanOrEqualTo(2);
        System.out.printf("[PERF] scenario_reset_all_100: sql=%d, ms=%d%n", resetAllSql, resetAllMs);

        Set<String> active = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            active.add("sc-" + i);
        }
        s.clear();
        t0 = System.nanoTime();
        int deletedOrphans = scenarioService.deleteOrphans(active);
        long deleteOrphansMs = (System.nanoTime() - t0) / 1_000_000;
        long deleteOrphansSql = s.getPrepareStatementCount();
        assertThat(deletedOrphans).isEqualTo(90);
        assertThat(deleteOrphansSql).as("scenario deleteOrphans must use single bulk DELETE").isLessThanOrEqualTo(2);
        System.out.printf("[PERF] scenario_delete_orphans_90_of_100: sql=%d, ms=%d%n", deleteOrphansSql, deleteOrphansMs);
    }

    @Test
    void benchmarkHotPathsAndConcurrencyStability() throws Exception {
        // 1. HttpForwardOverrides.apply hot path (50,000 iterations)
        String overridesJson = "{\"path\":\"/v2/orders\",\"setHeaders\":{\"X-Env\":\"prod\",\"X-Region\":\"ap-east\"},"
                + "\"removeHeaders\":[\"X-Debug\"],\"setQuery\":{\"mode\":\"fast\"},\"removeQuery\":[\"legacy\"]}";
        MockRequest baseReq = MockRequest.builder()
                .targetHost("api.example.com")
                .path("/v1/orders")
                .method("POST")
                .headers(Map.of("X-Debug", "1", "Accept", "application/json"))
                .queryString("legacy=true&id=42")
                .build();

        // Warmup
        for (int i = 0; i < 5_000; i++) {
            HttpForwardOverrides.apply(baseReq, overridesJson);
        }
        int forwardIters = 50_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < forwardIters; i++) {
            MockRequest out = HttpForwardOverrides.apply(baseReq, overridesJson);
            assertThat(out.getPath()).isEqualTo("/v2/orders");
        }
        long forwardNs = System.nanoTime() - t0;
        System.out.printf("[PERF] hot_forward_overrides_%d: ms=%.2f, ops_per_sec=%.0f%n",
                forwardIters, forwardNs / 1e6, forwardIters / (forwardNs / 1e9));

        // 2. ResponseTemplateService matches helper hot path (20,000 iterations)
        String template = "{{#if (matches request.body '^[A-Za-z0-9_-]{3,32}$')}}MATCHED{{else}}NO{{/if}}";
        var tplCtx = ResponseTemplateService.TemplateContext.of(
                "/v1/check", "POST", "", Map.of(), "order_12345_ok");
        for (int i = 0; i < 2_000; i++) {
            responseTemplateService.render(template, tplCtx);
        }
        int tplIters = 20_000;
        t0 = System.nanoTime();
        for (int i = 0; i < tplIters; i++) {
            String rendered = responseTemplateService.render(template, tplCtx);
            assertThat(rendered).isEqualTo("MATCHED");
        }
        long tplNs = System.nanoTime() - t0;
        System.out.printf("[PERF] hot_template_matches_%d: ms=%.2f, ops_per_sec=%.0f%n",
                tplIters, tplNs / 1e6, tplIters / (tplNs / 1e9));

        // 3. HttpMockPipeline parseHttpHeaders via buildResponse (50,000 iterations)
        HttpRule headerRule = HttpRule.builder()
                .id("hdr-rule")
                .httpStatus(200)
                .httpHeaders("{\"Content-Type\":\"application/json\",\"X-Custom-1\":\"alpha\",\"X-Custom-2\":\"beta\",\"Cache-Control\":\"no-cache\"}")
                .build();
        var probe = new HttpMockPipeline(null, null, null, null, null, null) {
            MockResponse invokeBuild(HttpRule r, MockRequest req, String body) {
                return buildResponse(r, req, body);
            }
        };
        for (int i = 0; i < 5_000; i++) {
            probe.invokeBuild(headerRule, baseReq, "{}");
        }
        int hdrIters = 50_000;
        t0 = System.nanoTime();
        for (int i = 0; i < hdrIters; i++) {
            MockResponse resp = probe.invokeBuild(headerRule, baseReq, "{}");
            assertThat(resp.getHeaders()).containsEntry("X-Custom-1", "alpha");
        }
        long hdrNs = System.nanoTime() - t0;
        System.out.printf("[PERF] hot_http_headers_%d: ms=%.2f, ops_per_sec=%.0f%n",
                hdrIters, hdrNs / 1e6, hdrIters / (hdrNs / 1e9));

        // 4. Concurrency & Stability Stress Test (16 threads x 5,000 ops = 80,000 concurrent ops)
        int threads = 16;
        int perThread = 5_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger failures = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        long stressStart = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                try {
                    startGate.await();
                    for (int i = 0; i < perThread; i++) {
                        MockRequest out = HttpForwardOverrides.apply(baseReq, overridesJson);
                        if (!"/v2/orders".equals(out.getPath()) || !"prod".equals(out.getHeaders().get("X-Env"))) {
                            failures.incrementAndGet();
                        }
                        MockResponse resp = probe.invokeBuild(headerRule, baseReq, "{}");
                        if (!"alpha".equals(resp.getHeaders().get("X-Custom-1"))) {
                            failures.incrementAndGet();
                        }
                        if ((i + tid) % 5 == 0) {
                            String rendered = responseTemplateService.render(template, tplCtx);
                            if (!"MATCHED".equals(rendered)) {
                                failures.incrementAndGet();
                            }
                        }
                    }
                } catch (Exception e) {
                    failures.incrementAndGet();
                }
            }));
        }
        startGate.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();
        long stressNs = System.nanoTime() - stressStart;
        assertThat(failures.get()).isZero();
        System.out.printf("[PERF] concurrency_stress_16x5000: ms=%.2f, failures=%d%n",
                stressNs / 1e6, failures.get());
    }
}
