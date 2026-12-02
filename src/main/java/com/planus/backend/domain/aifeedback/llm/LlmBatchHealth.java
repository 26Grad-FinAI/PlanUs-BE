package com.planus.backend.domain.aifeedback.llm;

import com.planus.backend.domain.aifeedback.ai.ActionEnricher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;

/**
 * 배치가 끝날 때 LLM 호출 결과를 보고, 문제가 있으면 {@code ERROR}로 남긴다 (#166).
 *
 * <p>LLM이 실패해도 서버는 템플릿 문장으로 넘어가 화면은 정상으로 보인다. 2026-11-30 모델 종료(404) 때 이것이 알아채지 못하는 장애가 됐다. 그래서
 * 호출 통계를 {@code INFO}로만 남기지 않고, 아래 두 경우는 {@code ERROR}로 올린다.
 *
 * <ul>
 *   <li>영구 장애(404·크레딧·키 오류) — 한 건이라도 있으면 사유와 함께
 *   <li>폴백 비율이 {@value #FALLBACK_RATIO_THRESHOLD_PERCENT}% 이상 — 호출이 {@value #MIN_CALLS}번 이상일 때
 * </ul>
 */
public final class LlmBatchHealth {

    static final int FALLBACK_RATIO_THRESHOLD_PERCENT = 50;
    static final long MIN_CALLS = 3;

    private LlmBatchHealth() {}

    /**
     * 한 경로의 호출 결과.
     *
     * @param name 경로 이름 (로그용)
     * @param ok 사용자에게 LLM 문장이 간 호출 수 (재시도 끝에 성공한 것 포함)
     * @param failed 템플릿·기본값으로 넘어간 호출 수 (서킷이 열려 건너뛴 것 포함)
     * @param permanentCause 영구 장애 사유, 없으면 null
     */
    public record Source(String name, long ok, long failed, String permanentCause) {
        long calls() {
            return ok + failed;
        }
    }

    public static Source of(LlmCallGuard.Stats s) {
        String cause = s.lastPermanentCause();
        if (cause == null && s.permanentFail() > 0) cause = "영구 장애 " + s.permanentFail() + "건";
        return new Source("문장 생성(AnthropicLlmClient)", s.callsOk(), s.callsFailed(), cause);
    }

    public static Source of(ActionEnricher.EnrichStats s) {
        return new Source("절약 카드 문구(ActionEnricher)", s.ok(), s.failed(), s.lastPermanentCause());
    }

    /** 문제가 있으면 사유를, 없으면 빈 값을 돌려준다. */
    public static Optional<String> assess(Source s) {
        if (s.permanentCause() != null) {
            return Optional.of(String.format(
                    "%s: 영구 장애 — 모델 종료·크레딧·키 오류일 수 있다. 사유: %s (성공 %d, 폴백 %d)",
                    s.name(), s.permanentCause(), s.ok(), s.failed()));
        }
        long calls = s.calls();
        if (calls >= MIN_CALLS && s.failed() * 100 >= calls * FALLBACK_RATIO_THRESHOLD_PERCENT) {
            return Optional.of(String.format(
                    "%s: 폴백 비율 %d%% (%d/%d) — 기준 %d%% 이상",
                    s.name(), s.failed() * 100 / calls, s.failed(), calls, FALLBACK_RATIO_THRESHOLD_PERCENT));
        }
        return Optional.empty();
    }

    /** 마지막 배치의 점검 결과. 로그에 접근하지 못해도 API로 확인하려고 메모리에 보관한다(재시작하면 사라짐). */
    public record Last(String batch, Instant finishedAt, String summary, List<String> alerts) {}

    private static volatile Last last;

    /** 마지막으로 끝난 배치의 점검 결과, 아직 없으면 null. */
    public static Last last() {
        return last;
    }

    /** 배치 종료 로그. 통계 요약은 {@code INFO}, 문제는 {@code ERROR}. */
    public static void report(Logger log, String batch, LlmCallGuard.Stats llm, ActionEnricher.EnrichStats enrich) {
        String summary = llm.summary();
        log.info("{} {}", batch, summary);
        List<String> alerts = new ArrayList<>();
        assess(of(llm)).ifPresent(alerts::add);
        if (enrich != null) {
            assess(of(enrich)).ifPresent(alerts::add);
        }
        alerts.forEach(m -> log.error("{} LLM 이상 감지 — {}", batch, m));
        last = new Last(batch, Instant.now(), summary, List.copyOf(alerts));
    }
}
