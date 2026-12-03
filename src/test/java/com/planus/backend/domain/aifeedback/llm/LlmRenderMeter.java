package com.planus.backend.domain.aifeedback.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * LLM 숫자 후검증 측정 도구 (테스트 전용).
 *
 * <p>{@link #wrap(LlmClient)}으로 실제 LLM 클라이언트를 감싸 {@link FeedbackRenderer}에 주입하면, 렌더 1회마다 LLM 호출 응답·지연·예외를
 * 기록한다. 운영 코드는 변경하지 않는다.
 *
 * <p>판정 원리: 렌더러는 숫자 후검증을 통과한 응답을 그대로 반환한다. 따라서
 * <ul>
 *   <li>최종 텍스트가 k번째 응답과 같으면 → k차 시도에서 통과 (앞선 k-1개 응답은 검증에서 거절)
 *   <li>어느 응답과도 다르고 예외·빈 응답이 있었으면 → 템플릿 폴백(오류/빈 응답)
 *   <li>그 외 → 템플릿 폴백(검증 실패, 모든 응답 거절)
 * </ul>
 *
 * <p>사용법: 렌더마다 {@link #begin()} → {@code renderer.render(ctx)} → {@link #end(String, String)}, 마지막에
 * {@link #print(String)}.
 */
public final class LlmRenderMeter {

    private final List<String> currentCalls = new ArrayList<>();
    private int currentErrors;
    private String currentPrompt;
    private Predicate<String> currentLegacyCheck;
    private int passedOnlyByNewRule;

    private int renders;
    private int totalCalls;
    private int responses;
    private int fallbackVerify;
    private int fallbackError;
    /** 첫 문장만 코드로 보정해 내보낸 LLM 응답 (#144). 템플릿 폴백과 구분한다. */
    private int firstSentenceCorrected;

    private final Map<Integer, Integer> passedAtAttempt = new TreeMap<>();
    private final List<Long> callMillis = new ArrayList<>();
    private final List<String> rejected = new ArrayList<>();
    /** 검증을 통과해 사용자에게 나간 LLM 응답. 검증기가 놓친 오류(누락)를 사람이 조사할 대상. */
    private final List<String> accepted = new ArrayList<>();
    /** 구조화 출력 원문(JSON) — 주장 분석용 (#170). */
    private final List<String> structured = new ArrayList<>();
    /** 컨텍스트별 프롬프트 (라벨 → 프롬프트). 응답의 숫자가 맞는지 사람이 대조할 근거. */
    private final Map<String, String> prompts = new LinkedHashMap<>();

    /** 실제 LLM 클라이언트를 감싸 호출을 기록하는 데코레이터를 반환한다. */
    public LlmClient wrap(LlmClient delegate) {
        return new LlmClient() {
            @Override
            public String complete(String systemPrompt, String userPrompt) {
                return record(userPrompt, () -> delegate.complete(systemPrompt, userPrompt));
            }

            /** 구조화 출력 호출도 같은 방식으로 기록한다 (#170). 기록되는 응답은 JSON 원문이다. */
            @Override
            public String completeStructured(
                    String systemPrompt, String userPrompt, java.util.Map<String, Object> schema) {
                String[] raw = {null};
                record(userPrompt, () -> {
                    raw[0] = delegate.completeStructured(systemPrompt, userPrompt, schema);
                    structured.add(raw[0]);
                    // 통과·폴백 판정은 사용자에게 보일 문장으로 한다. 형식이 깨진 응답은 빈 응답으로 센다
                    return FeedbackClaims.parse(raw[0])
                            .map(FeedbackClaims::text)
                            .orElse("");
                });
                return raw[0];
            }
        };
    }

    private String record(String userPrompt, java.util.function.Supplier<String> call) {
        if (currentPrompt == null) currentPrompt = userPrompt; // 재시도 프롬프트(거절 이유 포함)가 아닌 첫 프롬프트를 기록
        long start = System.nanoTime();
        try {
            String out = call.get();
            currentCalls.add(out);
            return out;
        } catch (RuntimeException e) {
            currentErrors++;
            throw e;
        } finally {
            callMillis.add((System.nanoTime() - start) / 1_000_000);
        }
    }

    /** 프롬프트에 이 표시가 있으면 마지막 문장을 코드가 붙이는 렌더다 (FeedbackRenderer 프롬프트의 [절약 액션] 줄). */
    private static final String ACTION_MODE_MARKER = "마지막 문장은 시스템이 붙인다";

    /** 렌더 1회 측정을 시작한다. */
    public void begin() {
        begin(null);
    }

    /**
     * 렌더 1회 측정을 시작한다.
     *
     * @param passesUnderLegacyRule 만원 단위 표현 허용(#111) 이전 규칙으로도 통과하는지 판정하는 함수. 통과 응답 중 이 함수가 false인 것은
     *                              "새 규칙으로 통과"로 표시한다. null이면 구분하지 않는다.
     */
    public void begin(Predicate<String> passesUnderLegacyRule) {
        currentCalls.clear();
        currentErrors = 0;
        currentPrompt = null;
        currentLegacyCheck = passesUnderLegacyRule;
    }

    /** 주간 피드백용 이전 규칙 판정 함수. */
    public static Predicate<String> legacyRule(FeedbackRenderer renderer, FeedbackRenderer.FeedbackContext ctx) {
        return text -> renderer.verifyNumbers(text, ctx, false);
    }

    /** 월말 결산용 이전 규칙 판정 함수. */
    public static Predicate<String> legacyRule(FeedbackRenderer renderer, FeedbackRenderer.MonthEndContext ctx) {
        return text -> renderer.verifyMonthEndNumbers(text, ctx, false);
    }

    /**
     * 렌더 1회 측정을 종료하고 판정 결과를 누적한다.
     *
     * @param finalText 렌더러가 반환한 최종 텍스트
     * @param label     출력용 식별자 (예: "제22주차")
     */
    public void end(String finalText, String label) {
        end(finalText, label, 0);
    }

    /**
     * 같은 컨텍스트를 반복 렌더할 때 사용한다. 거절 응답에는 반복 번호가 붙고(예: "제22주차 r2"), 프롬프트는 컨텍스트당 한 번만 기록된다.
     *
     * @param finalText 렌더러가 반환한 최종 텍스트
     * @param label     컨텍스트 식별자 (예: "제22주차")
     * @param rep       반복 번호 (1부터). 0이면 번호를 붙이지 않는다.
     */
    public void end(String finalText, String label, int rep) {
        renders++;
        totalCalls += currentCalls.size() + currentErrors;
        responses += (int) currentCalls.stream().filter(LlmRenderMeter::hasText).count();

        // 코드가 마지막 문장을 붙이는 렌더(프롬프트에 표시됨)만 행동 문장을 떼고 판정한다 — 그 밖의 렌더는 템플릿이 세 문장이어도 폴백으로 센다
        boolean actionMode = currentPrompt != null && currentPrompt.contains(ACTION_MODE_MARKER);
        // 행동 문장을 뗀 앞 두 문장으로 통과·첫 문장 보정을 판정한다
        String body = actionMode ? FeedbackRenderer.leadSentences(finalText) : finalText;
        int acceptedIdx = currentCalls.lastIndexOf(finalText);
        if (acceptedIdx < 0 && actionMode) acceptedIdx = acceptedWithActionSentence(body);
        int correctedIdx = acceptedIdx >= 0 ? -1 : correctedFrom(body, actionMode);
        if (acceptedIdx >= 0) {
            passedAtAttempt.merge(acceptedIdx + 1, 1, Integer::sum);
        } else if (correctedIdx >= 0) {
            firstSentenceCorrected++;
        } else if (currentErrors > 0 || (!currentCalls.isEmpty() && !hasText(currentCalls.getLast()))) {
            fallbackError++;
        } else {
            fallbackVerify++;
        }

        String renderLabel = rep > 0 ? label + " r" + rep : label;
        if (currentPrompt != null) prompts.putIfAbsent(label, currentPrompt);
        if (acceptedIdx >= 0) {
            boolean newRuleOnly = currentLegacyCheck != null && !currentLegacyCheck.test(finalText);
            if (newRuleOnly) passedOnlyByNewRule++;
            accepted.add("[" + renderLabel + " / 시도 " + (acceptedIdx + 1) + (newRuleOnly ? " | 새 규칙으로 통과" : "") + "] "
                    + finalText);
        } else if (correctedIdx >= 0) {
            // 사용자에게 나간 문장이므로 판정 대상에 넣는다
            accepted.add("[" + renderLabel + " / 시도 " + (correctedIdx + 1) + " | 첫 문장 보정] " + finalText);
        }
        String outcome = acceptedIdx >= 0 ? (acceptedIdx + 1) + "차 통과" : correctedIdx >= 0 ? "첫 문장 보정" : "폴백";
        int rejectedUntil = acceptedIdx >= 0 ? acceptedIdx : currentCalls.size();
        for (int i = 0; i < rejectedUntil; i++) {
            if (!hasText(currentCalls.get(i))) continue;
            rejected.add("[" + renderLabel + " / 시도 " + (i + 1) + " | 최종: " + outcome + "] " + currentCalls.get(i));
        }
    }

    /**
     * 최종 텍스트가 어떤 응답의 첫 문장만 코드 문장으로 바꾼(또는 앞에 붙인) 결과인지. 첫 문장을 뺀 나머지가 그 응답의 끝과 같으면 보정으로 본다.
     *
     * @return 원 응답의 순번(0부터), 아니면 -1
     */
    /**
     * 절약 액션이 있는 주는 마지막 문장을 코드가 붙인다 (#146). 마지막 문장을 뺀 나머지가 어떤 응답의 앞 두 문장과 같으면 그 응답이 통과한 것이다.
     *
     * @return 통과한 응답의 순번(0부터), 아니면 -1
     */
    private int acceptedWithActionSentence(String lead) {
        for (int i = currentCalls.size() - 1; i >= 0; i--) {
            String call = currentCalls.get(i);
            if (hasText(call) && FeedbackRenderer.leadSentences(call).equals(lead)) return i;
        }
        return -1;
    }

    private int correctedFrom(String finalText, boolean actionMode) {
        int cut = finalText.indexOf(". ");
        if (cut < 0) return -1;
        String rest = finalText.substring(cut + 2).strip();
        if (rest.isEmpty()) return -1;
        for (int i = currentCalls.size() - 1; i >= 0; i--) {
            String call = currentCalls.get(i);
            if (!hasText(call)) continue;
            // 행동 모드에서는 LLM이 세 문장을 써도 앞 두 문장만 쓰이므로 앞 두 문장의 끝과 비교한다
            String compared = actionMode ? FeedbackRenderer.leadSentences(call) : call.strip();
            if (compared.endsWith(rest)) return i;
        }
        return -1;
    }

    /** 누적 집계를 표준 출력으로 내보낸다. */
    public void print(String title) {
        System.out.printf("%n=== %s — 숫자 후검증 집계 ===%n", title);
        if (renders == 0) {
            System.out.println("렌더 없음 — 집계 생략");
            return;
        }
        int firstPass = passedAt(1);
        int passed = llmTextUsed();
        System.out.printf("렌더 수               : %d%n", renders);
        System.out.printf("LLM 호출 수           : %d (렌더당 평균 %.2f회)%n", totalCalls, (double) totalCalls / renders);
        System.out.printf(
                "LLM 응답 단위 불일치율 : %d/%d = %.1f%% (빈 응답·예외 제외)%n",
                rejected.size(), responses, pct(rejected.size(), responses));
        System.out.printf("1차 시도 통과          : %d/%d = %.1f%%%n", firstPass, renders, pct(firstPass, renders));
        passedAtAttempt.forEach((k, v) -> {
            if (k > 1) System.out.printf("%d차 시도에서 통과       : %d%n", k, v);
        });
        System.out.printf("최종 LLM 문장 사용      : %d/%d = %.1f%%%n", passed, renders, pct(passed, renders));
        System.out.printf("  └ 새 규칙으로만 통과  : %d (만원 단위 표현 허용 #111이 없었다면 거절)%n", passedOnlyByNewRule);
        System.out.printf("첫 문장 보정(코드 문장) : %d%n", firstSentenceCorrected);
        System.out.printf("템플릿 폴백(검증 실패)  : %d%n", fallbackVerify);
        System.out.printf("템플릿 폴백(오류/빈 응답): %d%n", fallbackError);
        // 검사를 엄하게 하면 판정 오류율은 내려가도 폴백이 늘어난다 — 오류율과 함께 반드시 보고 (#143)
        System.out.printf(
                "템플릿 폴백률         : %d/%d = %.1f%%%n",
                fallbackVerify + fallbackError, renders, pct(fallbackVerify + fallbackError, renders));

        List<Long> sorted = callMillis.stream().sorted().toList();
        if (!sorted.isEmpty()) {
            LongSummaryStatistics s = sorted.stream().mapToLong(Long::longValue).summaryStatistics();
            System.out.printf(
                    "LLM 호출 지연(ms)       : avg %.0f / p50 %d / p95 %d / max %d%n",
                    s.getAverage(), percentile(sorted, 0.50), percentile(sorted, 0.95), s.getMax());
        }

        System.out.printf("%n--- 검증에서 거절된 LLM 응답 %d건 ---%n", rejected.size());
        rejected.forEach(r -> System.out.println(r.replace("\n", " ⏎ ")));
        System.out.printf("%n--- 검증을 통과한 LLM 응답 %d건 (누락 조사 대상) ---%n", accepted.size());
        accepted.forEach(a -> System.out.println(a.replace("\n", " ⏎ ")));
        if (!structured.isEmpty()) {
            System.out.printf("%n--- 구조화 출력 원문 %d건 (#170 주장 분석용) ---%n", structured.size());
            structured.forEach(j -> System.out.println("[JSON] " + j.replace('\n', ' ')));
        }
        System.out.printf("%n--- 컨텍스트별 프롬프트 %d건 (응답 숫자 대조용) ---%n", prompts.size());
        prompts.forEach((label, prompt) -> System.out.printf("[%s]%n%s%n", label, prompt));
    }

    // ── 조회 (판정 로직 검증용) ──

    /** 이번 렌더에서 LLM 호출이 있었는지. LOW_DATA처럼 LLM 없이 끝나는 렌더를 집계에서 빼는 용도. */
    public boolean hasCallsInCurrentRender() {
        return !currentCalls.isEmpty() || currentErrors > 0;
    }

    public int renders() {
        return renders;
    }

    public int totalCalls() {
        return totalCalls;
    }

    public int passedAt(int attempt) {
        return passedAtAttempt.getOrDefault(attempt, 0);
    }

    public int llmTextUsed() {
        return passedAtAttempt.values().stream().mapToInt(Integer::intValue).sum();
    }

    public int fallbackVerify() {
        return fallbackVerify;
    }

    public int fallbackError() {
        return fallbackError;
    }

    public int firstSentenceCorrected() {
        return firstSentenceCorrected;
    }

    public int rejectedCount() {
        return rejected.size();
    }

    public List<String> rejectedLines() {
        return List.copyOf(rejected);
    }

    public int passedOnlyByNewRule() {
        return passedOnlyByNewRule;
    }

    public List<String> acceptedLines() {
        return List.copyOf(accepted);
    }

    public int responses() {
        return responses;
    }

    // ── 내부 ──

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static double pct(int num, int den) {
        return den == 0 ? 0.0 : 100.0 * num / den;
    }

    /** nearest-rank 백분위수. */
    private static long percentile(List<Long> sorted, double p) {
        int rank = (int) Math.ceil(p * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }
}
