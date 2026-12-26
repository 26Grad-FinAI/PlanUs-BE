package com.planus.backend.domain.aifeedback.llm;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.planus.backend.domain.aifeedback.cause.CauseSignals;
import com.planus.backend.domain.aifeedback.core.Confidence;
import com.planus.backend.domain.aifeedback.core.FeedbackType;
import com.planus.backend.domain.aifeedback.core.PacingComparator.PacingDisplay;
import com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.ActionSummary;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.CategoryOverspend;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.CategoryResult;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.FeedbackContext;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.MonthEndContext;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.TransactionHighlight;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 검사기 골든셋 파일 형식과 분석 재료 변환 (#198).
 *
 * <p>파일은 {@code src/test/resources/eval/golden/}에 있다. 분석 재료는 사례마다 반복하지 않도록 이름 붙인 맥락으로 두고, 사례는 그 이름을 가리킨다.
 * 값을 적지 않은 필드는 아래 기본값을 쓴다. 형식 설명은 {@code docs/ai-feedback/eval-golden.md}.
 */
final class GoldenSet {

    /** 날짜(LocalDate·YearMonth)를 읽고, 적지 않기로 한 필드 이름의 오타는 거부한다. */
    private static final ObjectMapper MAPPER =
            new ObjectMapper().findAndRegisterModules().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private GoldenSet() {}

    /** 사례의 기대 판정. */
    enum Expect {
        /** 검사기가 거절해야 하는 문장 (사람 판정 X, 또는 X로 확인된 형태). */
        REJECT,
        /** 검사기가 통과시켜야 하는 문장 (사람 판정 O, 또는 과거 오탐). */
        PASS
    }

    /** 사례 상태. */
    enum Status {
        /** 지금 검사기가 기대대로 판정해야 한다. 어긋나면 테스트 실패. */
        ACTIVE,
        /** 지금 검사기가 기대대로 판정하지 못한다고 알려진 사례. 실패로 두지 않고 기록만 한다. */
        KNOWN_MISS
    }

    /**
     * @param id      사례 ID (파일 안에서 유일)
     * @param source  출처 — 이슈 번호와 실험·판정 항목 (예: "#141 재측정 J037")
     * @param type    오류 유형 — 판정 기준서({@code judging-rubric.md})의 X 유형 코드, 또는 {@code 형식}
     * @param context 분석 재료 이름
     * @param text    검사할 응답 문장
     * @param expect  기대 판정
     * @param reason  REJECT일 때 기대 거절 이유 (검사 이름). KNOWN_MISS면 생략 가능
     * @param status  생략하면 ACTIVE
     * @param note    판정 근거·재구성 여부 등
     */
    record Case(
            String id,
            String source,
            String type,
            String context,
            String text,
            Expect expect,
            String reason,
            Status status,
            String note) {

        Status statusOrDefault() {
            return status == null ? Status.ACTIVE : status;
        }
    }

    record WeeklyFile(String description, Map<String, WeeklyContext> contexts, List<Case> cases) {}

    record MonthEndFile(String description, Map<String, MonthEndInput> contexts, List<Case> cases) {}

    static WeeklyFile loadWeekly(String resource) {
        return read(resource, WeeklyFile.class);
    }

    static MonthEndFile loadMonthEnd(String resource) {
        return read(resource, MonthEndFile.class);
    }

    private static <T> T read(String resource, Class<T> type) {
        try (InputStream in = GoldenSet.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("골든셋 파일 없음: " + resource);
            return MAPPER.readValue(in, type);
        } catch (IOException e) {
            throw new UncheckedIOException("골든셋 파일 읽기 실패: " + resource, e);
        }
    }

    // ── 주간 분석 재료 ──

    /**
     * 주간 분석 재료. 생략한 값의 기본: 월말 예상 800,000원, 가용예산 1,000,000원, 저축 영향 +200,000원, 유형 ALERT,
     * 남은 일수 -1(모름 — 시점 검사 안 함), 나머지 0·없음.
     *
     * @param pacing 이번 달 누적 비율과 보통 이맘때 비율 (예: 0.41, 0.84)
     */
    record WeeklyContext(
            Long predictedMonthEnd,
            Long availableBudget,
            Long savingsImpact,
            FeedbackType feedbackType,
            Pacing pacing,
            Long weekTotal,
            Long prevWeekTotal,
            Long recent4WeekAvg,
            Integer remainingDays,
            List<Overspend> overspend,
            List<Action> actions,
            List<Highlight> highlights,
            Highlight weekLargest) {

        FeedbackContext toContext() {
            return new FeedbackContext(
                    or(predictedMonthEnd, 800_000L),
                    or(availableBudget, 1_000_000L),
                    or(savingsImpact, 200_000L),
                    0.8,
                    pacing == null ? null : pacing.toResult(),
                    false,
                    null,
                    0,
                    0,
                    Confidence.LOW,
                    null,
                    List.of(),
                    null,
                    or(weekTotal, 0L),
                    or(prevWeekTotal, 0L),
                    0.0,
                    list(overspend).stream().map(Overspend::toOverspend).toList(),
                    list(actions).stream().map(Action::toSummary).toList(),
                    list(highlights).stream().map(Highlight::toHighlight).toList(),
                    feedbackType == null ? FeedbackType.ALERT : feedbackType,
                    null,
                    Confidence.HIGH,
                    null,
                    0,
                    or(remainingDays, -1),
                    or(recent4WeekAvg, 0L),
                    weekLargest == null ? null : weekLargest.toHighlight());
        }
    }

    record Pacing(double current, double usual) {
        PacingResult toResult() {
            return new PacingResult(
                    current, usual, usual == 0 ? 0 : current / usual, null, 3, PacingDisplay.MEDIAN, null, null);
        }
    }

    /**
     * @param over         월말 예상 초과액
     * @param thisWeek     이번 주 그 카테고리 지출
     * @param count        이번 주 건수
     * @param merchants    거래처별 이번 주 건수 (순서 유지)
     * @param usualMonthly 예산 없는 카테고리의 평소 월 지출
     * @param cause        초과 원인 — FREQUENCY / UNIT_PRICE / BOTH
     * @param largest      이번 달 초과의 큰 부분인 한 건
     */
    record Overspend(
            String category,
            long over,
            long thisWeek,
            Integer count,
            LinkedHashMap<String, Integer> merchants,
            Long usualMonthly,
            String cause,
            Largest largest) {

        CategoryOverspend toOverspend() {
            CauseSignals signals = cause == null
                    ? null
                    : new CauseSignals(null, cause, 0, 0, Map.of(), Map.of(), null, List.of(), false);
            Largest l = largest == null ? new Largest(0, null, null, false, null) : largest;
            return new CategoryOverspend(
                    category,
                    over,
                    thisWeek,
                    signals,
                    or(count, 0),
                    merchants == null ? Map.of() : merchants,
                    or(usualMonthly, 0L),
                    l.won(),
                    l.label(),
                    l.date(),
                    l.thisWeek(),
                    l.emotion());
        }
    }

    record Largest(long won, String label, LocalDate date, boolean thisWeek, String emotion) {}

    record Action(String category, long reduction, Long remainingExpected) {
        ActionSummary toSummary() {
            return new ActionSummary(category, reduction, null, 0.5, or(remainingExpected, 0L));
        }
    }

    record Highlight(LocalDate date, String category, long amount, String memo, String emotion, Integer count) {
        TransactionHighlight toHighlight() {
            return new TransactionHighlight(date, category, amount, memo, emotion, or(count, 1));
        }
    }

    // ── 월말 결산 재료 ──

    /** 월말 결산 재료. {@code budgetDiff} > 0 이면 절약, < 0 이면 초과. */
    record MonthEndInput(
            YearMonth yearMonth,
            long actualTotal,
            long availableBudget,
            long budgetDiff,
            List<Result> overspend,
            List<Result> saving) {

        MonthEndContext toContext() {
            return new MonthEndContext(
                    yearMonth,
                    actualTotal,
                    availableBudget,
                    budgetDiff,
                    list(overspend).stream().map(Result::toResult).toList(),
                    list(saving).stream().map(Result::toResult).toList());
        }
    }

    /**
     * @param amount  초과·절약 금액 (양수)
     * @param vsUsual true면 예산이 아니라 직전 3개월 평균과 비교
     * @param spent   실제 지출 (모르면 생략)
     * @param base    비교 기준 금액 (모르면 생략)
     */
    record Result(String category, long amount, Boolean vsUsual, Long spent, Long base) {
        CategoryResult toResult() {
            return new CategoryResult(category, amount, Boolean.TRUE.equals(vsUsual), or(spent, 0L), or(base, 0L));
        }
    }

    private static <T> List<T> list(List<T> v) {
        return v == null ? List.of() : v;
    }

    private static <T> T or(T v, T d) {
        return v == null ? d : v;
    }
}
