package com.planus.backend.domain.aifeedback.llm;

import com.planus.backend.domain.aifeedback.cause.CauseSignals;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Claim;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Sentence;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Subject;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Type;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.AnomalyBasis;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.AnomalyInfo;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.CategoryOverspend;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.FeedbackContext;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.MoneyMention;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.TransactionHighlight;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 구조화 출력의 주장을 분석 재료와 대조한다 (#170). 두 방향을 본다.
 *
 * <ol>
 *   <li>주장 → 재료: 주장이 가리키는 대상의 값이 주장한 값과 맞는가. 값이 맞아도 대상이 다르면 거절한다 (#144 숫자출처·대상기준 오류).
 *   <li>문장 → 주장: 문장의 금액·'가장 크다'·'N주 연속'이 모두 같은 문장의 주장으로 설명되는가. 설명되지 않는 표현이 있으면 주장을 빼서 검사를
 *       피한 것이므로 거절한다.
 * </ol>
 *
 * <p>금액이 맞는지는 기존 숫자 검사와 같은 반올림 기준({@link FeedbackRenderer#isAllowedExpression})을 쓴다.
 */
final class ClaimVerifier {

    private static final Pattern LARGEST = Pattern.compile("가장\\s*(?:컸|큰|크)");
    private static final Pattern STREAK = Pattern.compile("(\\d+)\\s*주\\s*(?:연속|째)");

    private ClaimVerifier() {}

    /** 문제가 있으면 첫 문제의 설명(재시도 때 LLM에 그대로 알려 준다)을, 없으면 빈 값. */
    static Optional<String> verify(FeedbackClaims claims, FeedbackContext c, FeedbackRenderer r) {
        for (Sentence s : claims.sentences()) {
            Optional<String> problem = verifySentence(s, c, r);
            if (problem.isPresent()) return problem;
        }
        return Optional.empty();
    }

    private static Optional<String> verifySentence(Sentence s, FeedbackContext c, FeedbackRenderer r) {
        List<Claim> amounts =
                s.claims().stream().filter(x -> x.type() == Type.AMOUNT).toList();

        // 주장 → 재료
        for (Claim a : amounts) {
            if (a.value() == null || a.subject() == null) return Optional.of("금액 주장에 대상이나 금액이 비어 있음");
            if (a.subject() == Subject.OTHER) continue; // 재료 안의 금액인지는 기존 숫자 검사가 본다
            List<Long> truths = truths(a, c);
            String label = label(a);
            if (truths.isEmpty()) return Optional.of("'" + label + "'은(는) 분석 재료에 없는 대상");
            if (truths.stream().noneMatch(t -> r.isAllowedExpression(a.value(), t))) {
                return Optional.of(String.format(
                        "'%s'은(는) %s인데 %,d원으로 씀",
                        label,
                        String.join(
                                " 또는 ",
                                truths.stream()
                                        .map(t -> String.format("%,d원", t))
                                        .toList()),
                        a.value()));
            }
        }

        // 문장 → 주장: 금액
        for (MoneyMention m : r.extractMoneyMentions(s.text())) {
            boolean covered = amounts.stream()
                    .anyMatch(a -> a.value() != null && (a.value() == m.value() || r.moneyMatches(m, a.value())));
            if (!covered) {
                return Optional.of(String.format("문장의 %,d원이 무엇의 금액인지 주장에 없음", m.value()));
            }
        }

        // '가장 크다'
        List<Claim> largest =
                s.claims().stream().filter(x -> x.type() == Type.LARGEST).toList();
        if (LARGEST.matcher(s.text()).find() && largest.isEmpty()) {
            return Optional.of("'가장 크다'를 썼지만 무엇이 가장 큰지 주장에 없음");
        }
        for (Claim l : largest) {
            Optional<String> p = verifyLargest(l, c);
            if (p.isPresent()) return p;
        }

        // 'N주 연속'
        List<Claim> streaks =
                s.claims().stream().filter(x -> x.type() == Type.STREAK).toList();
        Matcher sm = STREAK.matcher(s.text());
        while (sm.find()) {
            int weeks = Integer.parseInt(sm.group(1));
            if (streaks.stream().noneMatch(x -> x.weeks() != null && x.weeks() == weeks)) {
                return Optional.of(weeks + "주 연속을 썼지만 어느 카테고리인지 주장에 없음");
            }
        }
        for (Claim st : streaks) {
            Optional<CategoryOverspend> ov = overspend(c, st.category());
            Integer truth = ov.map(CategoryOverspend::causeSignals)
                    .map(CauseSignals::repeatStreak)
                    .orElse(null);
            if (truth == null) return Optional.of("'" + st.category() + "'의 연속 초과 주수는 분석 재료에 없음");
            if (st.weeks() == null || !truth.equals(st.weeks())) {
                return Optional.of(String.format("'%s'은(는) %d주 연속 초과인데 %s주로 씀", st.category(), truth, st.weeks()));
            }
        }
        return Optional.empty();
    }

    private static Optional<String> verifyLargest(Claim l, FeedbackContext c) {
        if (l.subject() == Subject.LARGEST_TRANSACTION) {
            Optional<TransactionHighlight> top = c.largestTransaction();
            if (top.isEmpty()) return Optional.of("이번 주 가장 큰 한 건은 분석 재료에 없음");
            if (!same(top.get().categoryName(), l.category())) {
                return Optional.of(String.format(
                        "이번 주 가장 큰 한 건은 %s(%,d원)인데 %s(으)로 씀",
                        top.get().categoryName(), top.get().amountWon(), l.category()));
            }
            return Optional.empty();
        }
        if (l.subject() == Subject.LARGEST_CATEGORY) {
            // 재료에는 초과 예상 카테고리의 이번 주 지출만 있다. 그 안에서 가장 큰 카테고리인지 본다.
            Optional<CategoryOverspend> top =
                    c.overspendCategories().stream().max(Comparator.comparingLong(CategoryOverspend::thisWeekWon));
            if (top.isEmpty()) return Optional.of("카테고리별 이번 주 지출 순위는 분석 재료에 없음");
            if (!same(top.get().categoryName(), l.category())) {
                return Optional.of(String.format(
                        "이번 주 지출이 가장 큰 카테고리는 %s(%,d원)인데 %s(으)로 씀",
                        top.get().categoryName(), top.get().thisWeekWon(), l.category()));
            }
            return Optional.empty();
        }
        return Optional.of("'가장 크다' 주장의 대상은 LARGEST_TRANSACTION 또는 LARGEST_CATEGORY여야 함");
    }

    /** 주장이 가리키는 대상의 값들. 같은 대상이 재료에 여러 번(예: 같은 카테고리의 여러 거래) 나오면 모두. */
    static List<Long> truths(Claim a, FeedbackContext c) {
        List<Long> out = new ArrayList<>();
        switch (a.subject()) {
            case WEEK_TOTAL -> addPositive(out, c.weekTotalWon());
            case PREV_WEEK_TOTAL -> addPositive(out, c.prevWeekTotalWon());
            case USUAL_WEEK -> addPositive(out, c.recent4WeekAvgWon());
            case WEEK_VS_USUAL -> {
                if (c.weekTotalWon() > 0 && c.recent4WeekAvgWon() > 0)
                    out.add(Math.abs(c.weekTotalWon() - c.recent4WeekAvgWon()));
            }
            case MONTH_END_PREDICTED -> addPositive(out, c.predictedMonthEndWon());
            case BUDGET -> addPositive(out, c.availableBudgetWon());
            case SAVINGS_GAP -> {
                if (c.savingsImpactWon() < 0) out.add(Math.abs(c.savingsImpactWon()));
            }
            case CATEGORY_WEEK -> {
                overspend(c, a.category()).ifPresent(o -> addPositive(out, o.thisWeekWon()));
                if (same(c.anomalyCategoryName(), a.category())) addPositive(out, c.anomalyWeeklyAmountWon());
                for (AnomalyInfo ai : nullSafe(c.additionalHighAnomalies()))
                    if (same(ai.categoryName(), a.category())) addPositive(out, ai.weeklyAmountWon());
            }
            case CATEGORY_OVER -> overspend(c, a.category()).ifPresent(o -> addPositive(out, o.overAmountWon()));
            case TRANSACTION -> {
                for (TransactionHighlight h : nullSafe(c.weekHighlights()))
                    if (same(h.categoryName(), a.category())) addPositive(out, h.amountWon());
                c.largestTransaction()
                        .filter(t -> same(t.categoryName(), a.category()))
                        .ifPresent(t -> addPositive(out, t.amountWon()));
                if (same(c.anomalyCategoryName(), a.category())) addSingle(out, c.anomalyBasis());
                for (AnomalyInfo ai : nullSafe(c.additionalHighAnomalies()))
                    if (same(ai.categoryName(), a.category())) addSingle(out, ai.basis());
                overspend(c, a.category()).ifPresent(o -> addPositive(out, o.largestSingleWon()));
            }
            case EMOTION_WEEK -> {
                if (a.emotion() == null) break;
                if (a.category() != null) {
                    overspend(c, a.category())
                            .map(CategoryOverspend::causeSignals)
                            .map(CauseSignals::emotionAmounts)
                            .map(m -> m.get(a.emotion()))
                            .ifPresent(v -> addPositive(out, v));
                } else if (c.weekEmotion() != null) {
                    Long v = c.weekEmotion().amounts().get(a.emotion());
                    if (v != null) addPositive(out, v);
                }
            }
            default -> {}
        }
        return out.stream().distinct().toList();
    }

    private static String label(Claim a) {
        String what =
                switch (a.subject()) {
                    case WEEK_TOTAL -> "이번 주 총지출";
                    case PREV_WEEK_TOTAL -> "지난주 총지출";
                    case USUAL_WEEK -> "직전 4주 주당 평균";
                    case WEEK_VS_USUAL -> "이번 주와 평소의 차이";
                    case MONTH_END_PREDICTED -> "예상 월말 총지출";
                    case BUDGET -> "가용예산";
                    case SAVINGS_GAP -> "저축 목표에서 멀어지는 금액";
                    case CATEGORY_WEEK -> a.category() + "의 이번 주 지출";
                    case CATEGORY_OVER -> a.category() + "의 월말 예상 초과";
                    case TRANSACTION -> a.category() + " 거래 한 건";
                    case EMOTION_WEEK ->
                        (a.category() == null ? "" : a.category() + " ") + "이번 주 "
                                + FeedbackRenderer.emotionLabel(a.emotion()) + " 지출";
                    default -> a.subject().name();
                };
        return what;
    }

    private static Optional<CategoryOverspend> overspend(FeedbackContext c, String category) {
        if (category == null) return Optional.empty();
        return nullSafe(c.overspendCategories()).stream()
                .filter(o -> same(o.categoryName(), category))
                .findFirst();
    }

    private static boolean same(String a, String b) {
        return a != null && b != null && a.strip().equals(b.strip());
    }

    private static void addPositive(List<Long> out, long v) {
        if (v > 0) out.add(v);
    }

    private static void addSingle(List<Long> out, AnomalyBasis basis) {
        if (basis != null && basis.singleTransaction()) addPositive(out, basis.subjectWon());
    }

    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }
}
