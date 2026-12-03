package com.planus.backend.domain.aifeedback.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import com.planus.backend.domain.aifeedback.cause.CauseSignals;
import com.planus.backend.domain.aifeedback.core.Confidence;
import com.planus.backend.domain.aifeedback.core.FeedbackType;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Claim;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Sentence;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Subject;
import com.planus.backend.domain.aifeedback.llm.FeedbackClaims.Type;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.CategoryOverspend;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.FeedbackContext;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.TransactionHighlight;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class ClaimVerifierTest {

    private final FeedbackRenderer renderer = new FeedbackRenderer(mock(ObjectProvider.class));

    /** 식대 이번 주 142,400원(3주 연속), 기타 120,062원. 이번 주 가장 큰 한 건은 식대 48,500원. */
    private static FeedbackContext ctx() {
        CauseSignals food = new CauseSignals(
                1.4, "FREQUENCY", 0.8, 0.2, Map.of("REGRET", 1L), Map.of("REGRET", 48_500L), 3, List.of(), false);
        CauseSignals etc = new CauseSignals(null, "FREQUENCY", 0.8, 0.2, Map.of(), Map.of(), 8, List.of(), false);
        List<CategoryOverspend> over = List.of(
                new CategoryOverspend("식대", 290_392, 142_400, food, 9),
                new CategoryOverspend("기타", 131_902, 120_062, etc, 9));
        List<TransactionHighlight> highlights = List.of(
                new TransactionHighlight(LocalDate.of(2026, 5, 3), "식대", 48_500, "한사발포차", "REGRET"),
                new TransactionHighlight(LocalDate.of(2026, 5, 3), "기타", 44_704, "카카오페이", "NECESSARY"));
        return new FeedbackContext(
                1_599_427,
                1_000_000,
                -599_427,
                0.8,
                null,
                false,
                null,
                0,
                0,
                Confidence.LOW,
                null,
                List.of(),
                null,
                367_212,
                136_110,
                0,
                over,
                List.of(),
                highlights,
                FeedbackType.ALERT,
                null,
                Confidence.HIGH,
                null,
                0,
                28,
                317_180);
    }

    private static Claim amount(Subject s, String category, long value) {
        return new Claim(Type.AMOUNT, s, category, null, value, null);
    }

    private Optional<String> verify(String text, Claim... claims) {
        return ClaimVerifier.verify(new FeedbackClaims(List.of(new Sentence(text, List.of(claims)))), ctx(), renderer);
    }

    @Test
    @DisplayName("값과 대상이 모두 맞으면 통과 (반올림 표현 포함)")
    void correctClaims() {
        assertThat(verify(
                        "이번 주는 36만 7천 원을 써서 평소보다 5만 원 많이 썼어요.",
                        amount(Subject.WEEK_TOTAL, null, 367_000),
                        amount(Subject.WEEK_VS_USUAL, null, 50_000)))
                .isEmpty();
    }

    @Test
    @DisplayName("값은 재료에 있어도 가리키는 대상이 다르면 거절 — 숫자출처 오류")
    void rightValueWrongSubject() {
        // 142,400원은 식대의 이번 주 지출이지 기타의 것이 아니다
        assertThat(verify("기타에서 14만 2천 원을 썼어요.", amount(Subject.CATEGORY_WEEK, "기타", 142_000)))
                .get()
                .asString()
                .contains("기타의 이번 주 지출")
                .contains("120,062원");
    }

    @Test
    @DisplayName("이번 주와 이번 달을 섞으면 거절 — 대상기준 오류")
    void weekVsMonth() {
        assertThat(verify("이번 주는 160만 원을 썼어요.", amount(Subject.WEEK_TOTAL, null, 1_600_000)))
                .isPresent();
    }

    @Test
    @DisplayName("문장의 금액이 주장으로 설명되지 않으면 거절 — 주장을 빼서 검사를 피하는 것을 막는다")
    void uncoveredMoney() {
        assertThat(verify("이번 주는 36만 7천 원을 썼고 식대에 14만 원을 썼어요.", amount(Subject.WEEK_TOTAL, null, 367_000)))
                .get()
                .asString()
                .contains("140,000원이 무엇의 금액인지");
    }

    @Test
    @DisplayName("'가장 컸다'는 이번 주 가장 큰 한 건의 카테고리에만 — 사실반대 오류")
    void largest() {
        Claim ok = new Claim(Type.LARGEST, Subject.LARGEST_TRANSACTION, "식대", null, null, null);
        Claim wrong = new Claim(Type.LARGEST, Subject.LARGEST_TRANSACTION, "기타", null, null, null);
        assertThat(verify("기타 결제 4만 4,704원이 가장 컸어요.", amount(Subject.TRANSACTION, "기타", 44_704), wrong))
                .get()
                .asString()
                .contains("식대");
        assertThat(verify("식대 한 건 4만 8,500원이 가장 컸어요.", amount(Subject.TRANSACTION, "식대", 48_500), ok))
                .isEmpty();
        assertThat(verify("식대 한 건 4만 8,500원이 가장 컸어요.", amount(Subject.TRANSACTION, "식대", 48_500)))
                .get()
                .asString()
                .contains("무엇이 가장 큰지");
    }

    @Test
    @DisplayName("'가장 큰 카테고리'는 초과 예상 카테고리의 이번 주 지출 순위로 본다")
    void largestCategory() {
        assertThat(verify("기타 지출이 가장 컸어요.", new Claim(Type.LARGEST, Subject.LARGEST_CATEGORY, "기타", null, null, null)))
                .isPresent();
        assertThat(verify("식대 지출이 가장 컸어요.", new Claim(Type.LARGEST, Subject.LARGEST_CATEGORY, "식대", null, null, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("연속 주수를 다른 카테고리 것과 섞으면 거절 (#146 B 오류)")
    void streak() {
        assertThat(verify("식대는 8주 연속 예산을 넘었어요.", new Claim(Type.STREAK, null, "식대", null, null, 8)))
                .get()
                .asString()
                .contains("3주 연속");
        assertThat(verify("식대는 3주 연속 예산을 넘었어요.", new Claim(Type.STREAK, null, "식대", null, null, 3)))
                .isEmpty();
        assertThat(verify("식대는 3주 연속 예산을 넘었어요.")).isPresent();
    }

    @Test
    @DisplayName("감정 금액은 이번 주 전체 또는 카테고리 안 합계와 대조")
    void emotion() {
        assertThat(verify(
                        "식대에서 후회한 지출이 4만 8,500원이에요.",
                        new Claim(Type.AMOUNT, Subject.EMOTION_WEEK, "식대", "REGRET", 48_500L, null)))
                .isEmpty();
        assertThat(verify(
                        "식대에서 후회한 지출이 9만 원이에요.",
                        new Claim(Type.AMOUNT, Subject.EMOTION_WEEK, "식대", "REGRET", 90_000L, null)))
                .isPresent();
    }

    @Test
    @DisplayName("재료에 없는 대상은 거절, OTHER는 기존 숫자 검사에 맡긴다")
    void missingSubjectAndOther() {
        assertThat(verify("교통에 3만 원을 썼어요.", amount(Subject.CATEGORY_WEEK, "교통", 30_000)))
                .get()
                .asString()
                .contains("분석 재료에 없는 대상");
        assertThat(verify("지난주보다 23만 원 늘었어요.", amount(Subject.OTHER, null, 231_102)))
                .isEmpty();
    }

    @Test
    @DisplayName("구조화 응답을 읽고, 형식이 깨지면 빈 값")
    void parse() {
        String json =
                """
                {"sentences":[{"text":"이번 주는 36만 7천 원을 썼어요.","claims":[
                  {"type":"AMOUNT","subject":"WEEK_TOTAL","category":null,"emotion":null,"value":367000,"weeks":null}]}]}
                """;
        FeedbackClaims parsed = FeedbackClaims.parse(json).orElseThrow();
        assertThat(parsed.text()).isEqualTo("이번 주는 36만 7천 원을 썼어요.");
        assertThat(parsed.sentences().getFirst().claims().getFirst().subject()).isEqualTo(Subject.WEEK_TOTAL);
        assertThat(FeedbackClaims.parse("이번 주는 …")).isEmpty();
        assertThat(FeedbackClaims.parse("{\"sentences\":[]}")).isEmpty();
    }

    @Test
    @DisplayName("스키마: 모든 객체가 additionalProperties=false이고 모든 필드가 required (구조화 출력 요건)")
    @SuppressWarnings("unchecked")
    void schema() {
        Map<String, Object> root = FeedbackClaims.schema();
        assertThat(root).containsEntry("additionalProperties", false);
        Map<String, Object> sentence = (Map<String, Object>)
                ((Map<String, Object>) ((Map<String, Object>) root.get("properties")).get("sentences")).get("items");
        Map<String, Object> claim = (Map<String, Object>)
                ((Map<String, Object>) ((Map<String, Object>) sentence.get("properties")).get("claims")).get("items");
        assertThat(claim).containsEntry("additionalProperties", false);
        assertThat((List<String>) claim.get("required"))
                .containsExactly("type", "subject", "category", "emotion", "value", "weeks");
        assertThat(FeedbackClaims.schema()).isEqualTo(root); // 매번 같은 스키마
    }

    @Test
    @DisplayName("렌더러: 주장이 틀리면 이유를 담아 재시도하고, 맞으면 문장을 쓴다")
    void rendererRetriesWithDetail() {
        LlmClient client = mock(LlmClient.class);
        ObjectProvider<LlmClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(client);
        FeedbackRenderer r = new FeedbackRenderer(provider);
        r.setClaimsEnabled(true);
        String wrong =
                """
                {"sentences":[{"text":"이번 주는 36만 7천 원을 써서 평소보다 5만 원 많이 썼어요.","claims":[
                  {"type":"AMOUNT","subject":"WEEK_TOTAL","category":null,"emotion":null,"value":367000,"weeks":null},
                  {"type":"AMOUNT","subject":"SAVINGS_GAP","category":null,"emotion":null,"value":50000,"weeks":null}]}]}
                """;
        String right = wrong.replace("SAVINGS_GAP", "WEEK_VS_USUAL");
        when(client.completeStructured(anyString(), anyString(), any())).thenReturn(wrong, right);

        String text = r.render(ctx()).text();

        assertThat(text).startsWith("이번 주는 36만 7천 원을 써서 평소보다 5만 원 많이 썼어요.");
        org.mockito.Mockito.verify(client, times(2)).completeStructured(anyString(), anyString(), any());
        org.mockito.Mockito.verify(client, never()).complete(anyString(), anyString());
    }
}
