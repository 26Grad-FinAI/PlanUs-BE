package com.planus.backend.domain.aifeedback.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.planus.backend.domain.aifeedback.ai.ActionEnricher;
import com.planus.backend.domain.aifeedback.llm.LlmBatchHealth.Source;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LlmBatchHealthTest {

    @Test
    @DisplayName("전부 성공하면 문제 없음")
    void healthy() {
        assertThat(LlmBatchHealth.assess(new Source("x", 20, 0, null))).isEmpty();
    }

    @Test
    @DisplayName("영구 장애 사유가 있으면 비율과 관계없이 사유와 함께 경고")
    void permanentCauseAlwaysAlerts() {
        var alert = LlmBatchHealth.assess(new Source("x", 19, 1, "HTTP 404 model: claude-sonnet-4-5 was not found"));
        assertThat(alert).isPresent();
        assertThat(alert.get()).contains("영구 장애").contains("claude-sonnet-4-5 was not found");
    }

    @Test
    @DisplayName("폴백 비율이 50% 이상이면 경고, 49%이면 경고 없음")
    void ratioThreshold() {
        assertThat(LlmBatchHealth.assess(new Source("x", 10, 10, null))).isPresent();
        assertThat(LlmBatchHealth.assess(new Source("x", 51, 49, null))).isEmpty();
        assertThat(LlmBatchHealth.assess(new Source("x", 50, 50, null))).isPresent();
    }

    @Test
    @DisplayName("호출이 3번 미만이면 비율로는 경고하지 않는다 (사용자가 적은 환경)")
    void tooFewCalls() {
        assertThat(LlmBatchHealth.assess(new Source("x", 0, 2, null))).isEmpty();
        assertThat(LlmBatchHealth.assess(new Source("x", 0, 3, null))).isPresent();
    }

    @Test
    @DisplayName("호출이 없으면(LLM 미사용) 경고 없음")
    void noCalls() {
        assertThat(LlmBatchHealth.assess(new Source("x", 0, 0, null))).isEmpty();
    }

    @Test
    @DisplayName("가드 통계: 영구 장애 시도는 있으나 사유가 비어 있으면 건수로 대신 알린다")
    void guardStatsPermanentWithoutCause() {
        var s = new LlmCallGuard.Stats(0, 0, 2, 0, 0, 0, 0, 2, null);
        assertThat(LlmBatchHealth.assess(LlmBatchHealth.of(s))).get().asString().contains("영구 장애 2건");
    }

    @Test
    @DisplayName("Spring AI 경로의 통계도 같은 기준으로 판단한다")
    void enrichStats() {
        assertThat(LlmBatchHealth.assess(LlmBatchHealth.of(new ActionEnricher.EnrichStats(1, 9, null))))
                .isPresent();
        assertThat(LlmBatchHealth.assess(LlmBatchHealth.of(new ActionEnricher.EnrichStats(9, 1, null))))
                .isEmpty();
    }

    @Test
    @DisplayName("report는 마지막 점검 결과를 보관한다 — 영구 장애면 alerts에 사유가 담긴다")
    void reportKeepsLast() {
        var log = org.slf4j.LoggerFactory.getLogger(LlmBatchHealthTest.class);
        LlmBatchHealth.report(log, "T", new LlmCallGuard.Stats(5, 0, 0, 0, 0, 0, 5, 0, null), null);
        assertThat(LlmBatchHealth.last().alerts()).isEmpty();

        LlmBatchHealth.report(log, "T", new LlmCallGuard.Stats(0, 0, 1, 0, 0, 0, 0, 4, "HTTP 404 not found"), null);
        assertThat(LlmBatchHealth.last().alerts()).hasSize(1);
        assertThat(LlmBatchHealth.last().alerts().get(0)).contains("404");
    }
}
