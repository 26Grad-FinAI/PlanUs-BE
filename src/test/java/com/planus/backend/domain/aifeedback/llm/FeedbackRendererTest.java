package com.planus.backend.domain.aifeedback.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.planus.backend.domain.aifeedback.cause.CauseSignals;
import com.planus.backend.domain.aifeedback.core.BandWidth;
import com.planus.backend.domain.aifeedback.core.Confidence;
import com.planus.backend.domain.aifeedback.core.FeedbackType;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.ActionSummary;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.CategoryOverspend;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.FeedbackContext;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.Rendered;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class FeedbackRendererTest {

    @SuppressWarnings("unchecked")
    private final ObjectProvider<LlmClient> llmProvider = mock(ObjectProvider.class);

    private final FeedbackRenderer renderer = new FeedbackRenderer(llmProvider);

    /**
     * 렌더러는 캐시 지점을 나눠 {@code complete(stable, variable, user)}를 부른다 (#189). 그 기본 구현이 둘을 이어 두 인자 메서드를 부르게 실제
     * 메서드를 호출하는 목을 쓴다. 그래야 두 인자 스텁과 검증이 모델이 받는 시스템 프롬프트 전체를 본다.
     */
    private static LlmClient llmMock() {
        return mock(
                LlmClient.class,
                org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.Answers.CALLS_REAL_METHODS));
    }

    // ── LOW_DATA ──

    @Test
    @DisplayName("LOW_DATA → LLM 호출 없이 결정적 메시지")
    void render_lowData_deterministicMessage() {
        FeedbackContext ctx =
                contextBuilder().feedbackType(FeedbackType.LOW_DATA).build();

        Rendered result = renderer.render(ctx);

        assertThat(result.text()).contains("기록이 평소보다 적어서");
        assertThat(result.confidence()).isEqualTo(Confidence.LOW);
        verifyNoInteractions(llmProvider);
    }

    // ── LLM 호출 ──

    @Test
    @DisplayName("ALERT → LLM 호출")
    void render_alert_callsLlm() {
        LlmClient client = llmMock();
        when(llmProvider.getIfAvailable()).thenReturn(client);
        // LLM이 정확한 금액을 사용하여 검증 통과
        when(client.complete(anyString(), anyString())).thenReturn("이번 달 약 800,000원을 쓸 것 같아요.");

        FeedbackContext ctx = contextBuilder()
                .feedbackType(FeedbackType.ALERT)
                .predictedMonthEndWon(800_000)
                .build();

        Rendered result = renderer.render(ctx);

        assertThat(result.text()).contains("800,000원");
        verify(client).complete(anyString(), anyString());
    }

    @Test
    @DisplayName("처음 2회 숫자 불일치, 3회째 일치 → LLM 텍스트 채택 + complete() 3회 호출")
    void render_retrySucceedsOnThirdAttempt() {
        LlmClient client = llmMock();
        when(llmProvider.getIfAvailable()).thenReturn(client);
        // 불일치 금액(600,000): allowed values(800,000 / 1,000,000 / 200,000)와 모두 5% 이상 오차
        // 일치 금액(800,000): predictedMonthEndWon과 정확히 일치
        when(client.complete(anyString(), anyString()))
                .thenReturn("이번 달 600,000원 쓸 것 같아요.") // 불일치
                .thenReturn("이번 달 600,000원 쓸 것 같아요.") // 불일치
                .thenReturn("이번 달 800,000원 쓸 것 같아요."); // 일치

        FeedbackContext ctx = contextBuilder()
                .feedbackType(FeedbackType.ALERT)
                .predictedMonthEndWon(800_000)
                .build();

        Rendered result = renderer.render(ctx);

        assertThat(result.text()).isEqualTo("이번 달 800,000원 쓸 것 같아요.");
        verify(client, times(3)).complete(anyString(), anyString());
    }

    @Test
    @DisplayName("LLM 예외 → 템플릿 폴백 (결정적 출력)")
    void render_llmFails_templateFallback() {
        LlmClient client = llmMock();
        when(llmProvider.getIfAvailable()).thenReturn(client);
        when(client.complete(anyString(), anyString())).thenThrow(new RuntimeException("timeout"));

        FeedbackContext ctx = alertContext();

        Rendered result = renderer.render(ctx);

        // LLM 없이 렌더링한 결과와 동일해야 함 (결정적 폴백)
        @SuppressWarnings("unchecked")
        ObjectProvider<LlmClient> noLlm = mock(ObjectProvider.class);
        when(noLlm.getIfAvailable()).thenReturn(null);
        FeedbackRenderer noLlmRenderer = new FeedbackRenderer(noLlm);
        Rendered expected = noLlmRenderer.render(ctx);

        assertThat(result.text()).isEqualTo(expected.text());
    }

    // ── 숫자 후검증 ──

    @Nested
    @DisplayName("숫자 후검증")
    class NumberVerificationTest {

        @Test
        @DisplayName("LLM 숫자가 원본과 일치 → 통과")
        void numberMatch_returnsLlmText() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("예상 지출 800,000원이에요.");

            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(800_000)
                    .build();

            Rendered result = renderer.render(ctx);

            assertThat(result.text()).isEqualTo("예상 지출 800,000원이에요.");
        }

        @Test
        @DisplayName("LLM 숫자 불일치 → 템플릿 폴백")
        void numberMismatch_templateFallback() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            // 800,000 → 900,000 (12.5% 오차)
            when(client.complete(anyString(), anyString())).thenReturn("예상 지출 900,000원이에요.");

            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(800_000)
                    .build();

            Rendered result = renderer.render(ctx);

            // 폴백 템플릿 사용 (LLM 텍스트가 아님)
            assertThat(result.text()).doesNotContain("900,000원");
        }

        @Test
        @DisplayName("반올림 허용: '약 8만원' vs 84,000 → 5% 이내 통과")
        void roundedNumber_passes() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            // 84,000 → "약 8만원" (80,000). 오차 4.8% → 통과
            when(client.complete(anyString(), anyString())).thenReturn("약 8만원 줄이면 돼요.");

            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(840_000)
                    .actions(List.of(new ActionSummary("외식·숙박", 84_000, "FREQUENCY", 1.0)))
                    .build();

            Rendered result = renderer.render(ctx);

            // 84,000의 만원 반올림 = 80,000 → collectAllowedValues에 포함 → 통과
            assertThat(result.text()).contains("8만원");
        }

        @Test
        @DisplayName("금액 아닌 숫자(퍼센트, 배율)는 검증 대상이 아님")
        void nonMoneyNumbers_ignored() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("보통 22% 쓰셨는데 지금은 35%예요. 평소의 2.3배입니다.");

            FeedbackContext ctx =
                    contextBuilder().feedbackType(FeedbackType.POSITIVE).build();

            Rendered result = renderer.render(ctx);

            // "원" 접미사 없는 숫자 → 검증 안 함 → 통과
            assertThat(result.text()).contains("22%");
        }
    }

    // ── extractMoneyValues 직접 테스트 ──

    @Test
    @DisplayName("extractMoneyValues: 다양한 금액 형식 파싱")
    void extractMoneyValues_variousFormats() {
        List<Long> values = renderer.extractMoneyValues("12만원과 5,000원, 8.4만원을 썼어요. 35%는 무시.");

        assertThat(values).containsExactly(120_000L, 5_000L, 84_000L);
    }

    // ── 시스템 프롬프트 톤 ──

    @Test
    @DisplayName("WIDE 밴드 → 시스템 프롬프트에 월초 톤 포함")
    void render_wideBand_systemPromptContainsEarlyMonthTone() {
        LlmClient client = llmMock();
        when(llmProvider.getIfAvailable()).thenReturn(client);
        when(client.complete(anyString(), anyString())).thenReturn("기록을 잘 남기고 계세요.");

        FeedbackContext ctx = contextBuilder()
                .feedbackType(FeedbackType.POSITIVE)
                .bandWidth(BandWidth.WIDE)
                .build();

        renderer.render(ctx);

        // 시스템 프롬프트 캡처
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(client).complete(captor.capture(), anyString());
        assertThat(captor.getValue()).contains("월초");
    }

    @Test
    @DisplayName("MEDIUM 밴드 → 시스템 프롬프트에 범위 표현 톤 포함")
    void render_mediumBand_systemPromptContainsRangeTone() {
        LlmClient client = llmMock();
        when(llmProvider.getIfAvailable()).thenReturn(client);
        when(client.complete(anyString(), anyString())).thenReturn("추이를 지켜보세요.");

        FeedbackContext ctx = contextBuilder()
                .feedbackType(FeedbackType.POSITIVE)
                .bandWidth(BandWidth.MEDIUM)
                .build();

        renderer.render(ctx);

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(client).complete(captor.capture(), anyString());
        assertThat(captor.getValue()).contains("범위");
    }

    @Test
    @DisplayName("NARROW 밴드 → 시스템 프롬프트에 확신 있는 톤 포함")
    void render_narrowBand_systemPromptContainsConfidentTone() {
        LlmClient client = llmMock();
        when(llmProvider.getIfAvailable()).thenReturn(client);
        when(client.complete(anyString(), anyString())).thenReturn("기록을 잘 남기고 계세요.");

        FeedbackContext ctx = contextBuilder()
                .feedbackType(FeedbackType.POSITIVE)
                .bandWidth(BandWidth.NARROW)
                .build();

        renderer.render(ctx);

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(client).complete(captor.capture(), anyString());
        assertThat(captor.getValue()).contains("구체적이고 확신 있는");
    }

    // ── 만원 단위 표현 허용 (#111, exp0 실측 사례 기반) ──

    @Nested
    @DisplayName("만원 단위 표현 허용 — 내림·올림 + 10% 이내")
    class ManWonBracketTest {

        @Test
        @DisplayName("천원 단위 내림·올림 + 10% 이내: 8,557원 → '8천 원'·'9천 원' 통과, '7천 원' 거절 (exp1 24주차)")
        void cheonWonBracket() {
            assertThat(renderer.isAllowedExpression(8_000, 8_557)).isTrue(); // 6.5%
            assertThat(renderer.isAllowedExpression(9_000, 8_557)).isTrue(); // 5.2%
            assertThat(renderer.isAllowedExpression(7_000, 8_557)).isFalse(); // 단위 밖
            assertThat(renderer.isAllowedExpression(2_000, 1_500)).isFalse(); // 33%
        }

        @Test
        @DisplayName("제안 속 예시 금액도 데이터에 없으면 거절 — 사용자 판정 (exp3 7월 결산 '예: 1만 5천원')")
        void exampleAmountInAdvice_rejected() {
            FeedbackContext ctx =
                    contextBuilder().feedbackType(FeedbackType.ALERT).build();

            assertThat(renderer.verifyNumbers("한 번 먹을 때 예산(예: 1만 5천원)을 정해보는 건 어떨까요?", ctx))
                    .isFalse();
        }

        @Test
        @DisplayName("만원 단위 내림 + 수식어: 117,266원 → '11만 원 넘게' 통과 (exp0 오탐 최다 사례)")
        void floorWithQualifier_passes() {
            assertThat(renderer.isAllowedExpression(110_000, 117_266)).isTrue(); // 6.2%
            assertThat(renderer.isAllowedExpression(100_000, 105_500)).isTrue(); // 5.2%
            assertThat(renderer.isAllowedExpression(80_000, 85_219)).isTrue(); // 6.1%
        }

        @Test
        @DisplayName("만원 단위 올림: 117,266원 → '12만 원' 통과")
        void ceil_passes() {
            assertThat(renderer.isAllowedExpression(120_000, 117_266)).isTrue();
            assertThat(renderer.isAllowedExpression(90_000, 85_219)).isTrue();
        }

        @Test
        @DisplayName("만원 단위를 벗어나면 거절: 117,266원 → '10만 원' / '13만 원'")
        void outsideBracket_rejected() {
            assertThat(renderer.isAllowedExpression(100_000, 117_266)).isFalse();
            assertThat(renderer.isAllowedExpression(130_000, 117_266)).isFalse();
        }

        @Test
        @DisplayName("만원 단위 안이어도 10% 초과면 거절: 14,400원 → '2만 원'(39%), 59,000원 → '5만 원'(15%)")
        void insideBracketButTooFar_rejected() {
            assertThat(renderer.isAllowedExpression(20_000, 14_400)).isFalse();
            assertThat(renderer.isAllowedExpression(50_000, 59_000)).isFalse();
        }

        @Test
        @DisplayName("[알려진 느슨함] 기존 반올림 규칙은 작은 금액에서 큰 차이를 허용: 14,400원 → '1만 원'(30%) 통과")
        void knownLooseness_smallAmountRounding() {
            // 만원 단위 반올림값(10,000)과 일치하므로 기존 규칙으로 통과한다. 이번 변경 전부터의 동작이며,
            // 통과 응답 누락 조사에서 문제가 확인되면 반올림 규칙에도 상대 오차 상한을 두는 것을 검토한다.
            assertThat(renderer.isAllowedExpression(10_000, 14_400)).isTrue();
        }

        @Test
        @DisplayName("원본이 만원 배수면 올림 없음: 110,000원 → '12만 원' 거절")
        void exactManWon_noCeil() {
            assertThat(renderer.isAllowedExpression(110_000, 110_000)).isTrue();
            assertThat(renderer.isAllowedExpression(120_000, 110_000)).isFalse();
        }

        @Test
        @DisplayName("1만원 미만은 기존 5% 규칙만 적용")
        void belowManWon_onlyTolerance() {
            assertThat(renderer.isAllowedExpression(5_000, 5_100)).isTrue();
            assertThat(renderer.isAllowedExpression(10_000, 5_100)).isFalse();
        }

        @Test
        @DisplayName("기존 규칙 유지: 5% 이내 / 만원 반올림값 5% 이내")
        void existingRulesKept() {
            assertThat(renderer.isAllowedExpression(800_000, 790_000)).isTrue(); // 1.3%
            assertThat(renderer.isAllowedExpression(80_000, 84_000)).isTrue(); // 반올림 8만
            assertThat(renderer.isAllowedExpression(900_000, 800_000)).isFalse(); // 12.5%
        }

        @Test
        @DisplayName("exp0 진짜 오류 회귀: 절약 액션에 없는 '10만 원 이상 절약'은 여전히 거절")
        void fabricatedSavings_stillRejected() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(1_142_719)
                    .savingsImpactWon(-142_719)
                    .actions(List.of(
                            new ActionSummary("기타", 73_932, null, 0.5), new ActionSummary("식료품", 31_175, null, 0.5)))
                    .build();

            assertThat(renderer.verifyNumbers("외식을 줄이면 월말까지 10만 원 이상 절약할 수 있어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyNumbers("기타에서 7만 원 넘게 줄이면 목표에 가까워져요.", ctx))
                    .isTrue();
        }
    }

    // ── 거래처 건수 후검증 (#111, exp8: "카카오페이·토스페이 결제가 7건" 5/40) ──

    @Nested
    @DisplayName("거래처 건수 후검증 — 거래처별 건수와 대조")
    class MerchantCountVerificationTest {

        private FeedbackContext ctx34() {
            java.util.Map<String, Integer> etc = new java.util.LinkedHashMap<>();
            etc.put("카카오페이", 3);
            etc.put("토스페이", 3);
            etc.put("네이버페이결제", 1);
            java.util.Map<String, Integer> fun = new java.util.LinkedHashMap<>();
            fun.put("롯데월드", 4);
            return contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(
                            new CategoryOverspend("기타", 346_563, 141_742, null, 7, etc),
                            new CategoryOverspend("오락문화", 25_691, 116_600, null, 4, fun)))
                    .build();
        }

        @Test
        @DisplayName("여러 거래처 + 카테고리 전체 건수 → 거절 (exp8 34주차 실제 문장)")
        void combinedNamesWithCategoryTotal_rejected() {
            assertThat(renderer.verifyMerchantCounts("기타는 카카오페이·토스페이 결제가 7건 발생했어요.", ctx34()))
                    .isFalse();
            assertThat(renderer.verifyMerchantCounts("기타 항목도 카카오페이·토스페이로 7건이 늘어났는데", ctx34()))
                    .isFalse();
        }

        @Test
        @DisplayName("거래처 건수 합이 맞으면 통과: '합쳐 6건', '카카오페이 3건, 토스페이 3건'")
        void correctCounts_pass() {
            assertThat(renderer.verifyMerchantCounts("토스페이·카카오페이 거래가 합쳐 6건이었어요.", ctx34()))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("기타가 14만 원(카카오페이 3건, 토스페이 3건 등)이었어요.", ctx34()))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("네이버페이 1건도 있었어요.", ctx34()))
                    .isTrue();
        }

        @Test
        @DisplayName("'N건 중 M건'은 뒤 숫자를 거래처 건수로 본다 (#122 실험 4, 26주차 '토스페이·카카오페이 출금이 12건 중 10건' 오탐)")
        void partOfCount() {
            assertThat(renderer.verifyMerchantCounts("카카오페이·토스페이 결제가 7건 중 6건이었어요.", ctx34()))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("카카오페이·토스페이 결제가 7건 중 5건이었어요.", ctx34()))
                    .isFalse();
            // '각각' — 이름마다 (#122 실험 9, 27주차 "카카오페이, 네이버페이 충전이 각각 2건씩" 오탐)
            assertThat(renderer.verifyMerchantCounts("카카오페이, 토스페이 결제가 각각 3건씩 있었어요.", ctx34()))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("카카오페이, 토스페이 결제가 각각 2건씩 있었어요.", ctx34()))
                    .isFalse();
        }

        @Test
        @DisplayName("묶인 거래 횟수도 검사: '롯데월드 3회' 거절, '롯데월드를 네 번' 통과")
        void groupedTransactionCount() {
            assertThat(renderer.verifyMerchantCounts("롯데월드 3회 방문으로 오락문화가 늘었어요.", ctx34()))
                    .isFalse();
            assertThat(renderer.verifyMerchantCounts("롯데월드를 네 번 다녀오면서 오락문화가 늘었어요.", ctx34()))
                    .isTrue();
        }

        @Test
        @DisplayName("검사하지 않는 경우: '등'·'포함'이 붙은 주장, 거래처 이름 없는 건수, 건수 없는 언급")
        void notChecked() {
            assertThat(renderer.verifyMerchantCounts("토스페이 출금 등 13건이 모두 필요한 지출이었어요.", ctx34()))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("기타 7건이 쌓였어요.", ctx34())).isTrue();
            // exp9b 30주차 오탐: 예시("같은")를 든 뒤 카테고리 전체 건수
            assertThat(renderer.verifyMerchantCounts("카카오페이 같은 결제가 7건 이어졌어요.", ctx34()))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("토스페이·카카오페이 결제가 여러 건 있었어요.", ctx34()))
                    .isTrue();
        }

        @Test
        @DisplayName("'한 건'은 여러 거래 중 하나를 가리키므로 총 건수 주장으로 보지 않음 (exp9 28·38주차 오탐)")
        void singleTransactionReference_notTreatedAsTotal() {
            assertThat(renderer.verifyMerchantCounts("카카오페이 한 건이 평소 기타 한 건 금액의 5.2배였어요.", ctx34()))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("토스페이로 결제한 한 건이 158,355원이었어요.", ctx34()))
                    .isTrue();
        }

        @Test
        @DisplayName("거래처 계열·모르는 이름 (exp10): '토스·네이버페이 6건'(토스페이 4 + 토스 1 + 네이버페이 1) 통과, '케이스포츠·노래방 7건' 검사 제외")
        void familyNameAndUnknownName() {
            java.util.Map<String, Integer> etc = new java.util.LinkedHashMap<>();
            etc.put("토스페이", 4);
            etc.put("네이버페이결제", 1);
            etc.put("토스", 1);
            java.util.Map<String, Integer> fun = new java.util.LinkedHashMap<>();
            fun.put("케이스포츠", 5);
            fun.put("렉스코인노래연습장", 2);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(
                            new CategoryOverspend("기타", 300_000, 140_203, null, 6, etc),
                            new CategoryOverspend("오락문화", 14_143, 18_000, null, 7, fun)))
                    .build();

            assertThat(renderer.verifyMerchantCounts("토스·네이버페이 거래가 6건 있었어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyMerchantCounts("토스페이·네이버페이 거래가 6건 있었어요.", ctx))
                    .isFalse(); // 4 + 1 = 5
            assertThat(renderer.verifyMerchantCounts("오락문화는 케이스포츠·노래방 7건으로 쌓였어요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("재시도 연동: 1차 '카카오페이·토스페이 결제가 7건' 거절 → 2차 '합쳐 6건' 채택")
        void retryOnMerchantCountMismatch() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString()))
                    .thenReturn("기타는 카카오페이·토스페이 결제가 7건 발생했어요.")
                    .thenReturn("기타는 카카오페이·토스페이 거래가 합쳐 6건이었어요.");

            Rendered result = renderer.render(ctx34());

            assertThat(result.text()).isEqualTo("기타는 카카오페이·토스페이 거래가 합쳐 6건이었어요.");
            verify(client, times(2)).complete(anyString(), anyString());
        }
    }

    // ── 금액 형식 인식 (#111, exp4: "5만 8,970원" 오인식 4건, "26만 9천 원" 미검사) ──

    @Nested
    @DisplayName("금액 형식 — 복합 표기 추출")
    class MoneyFormatTest {

        @Test
        @DisplayName("N만 N,NNN원 / N만 N천 원 / N천 N백 원 — exp1~4 실제 문장")
        void compoundKoreanAmounts() {
            assertThat(renderer.extractMoneyValues("회식 5만 8,970원이 평소 한 건 금액 1만 900원의 5.4배"))
                    .containsExactly(58_970L, 10_900L);
            assertThat(renderer.extractMoneyValues("이번 주 지출이 26만 9천원으로, 전주보다 10만 5천원 줄었어요"))
                    .containsExactly(269_000L, 105_000L);
            assertThat(renderer.extractMoneyValues("저축 목표에서 5만 4,586원 멀어졌어요. 37만 4,740원을 썼어요"))
                    .containsExactly(54_586L, 374_740L);
            assertThat(renderer.extractMoneyValues("식료품에서 7천 8백 원, 교통에서 8천 원 정도"))
                    .containsExactly(7_800L, 8_000L);
            assertThat(renderer.extractMoneyValues("1만 5천 3백 원")).containsExactly(15_300L);
        }

        @Test
        @DisplayName("기존 형식 유지: N만원, N.N만원, N,NNN원, 퍼센트 무시")
        void existingFormatsKept() {
            assertThat(renderer.extractMoneyValues("12만원과 5,000원, 8.4만원을 썼어요. 35%는 무시."))
                    .containsExactly(120_000L, 5_000L, 84_000L);
            assertThat(renderer.extractMoneyValues("5만 원 그리고 3,000원")).containsExactly(50_000L, 3_000L);
        }

        @Test
        @DisplayName("만원 뒤 다른 숫자가 금액이 아니면 합치지 않음: '5만 원 3건'")
        void notMergedAcrossNonMoney() {
            assertThat(renderer.extractMoneyValues("5만 원 3건이 나갔어요")).containsExactly(50_000L);
        }

        @Test
        @DisplayName("'5~6만 원대'는 5만~6.9만 범위 (exp3 31주차 오탐: 53,900·59,100원)")
        void rangeWithStart() {
            assertThat(renderer.extractMoneyMentions("FBS 출금이 5~6만 원대로 여러 건"))
                    .containsExactly(new FeedbackRenderer.MoneyMention(60_000, true, 50_000));

            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .weekHighlights(List.of(new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 9, 6), "기타", 53_900, "FBS 출금", "NECESSARY")))
                    .build();
            assertThat(renderer.verifyNumbers("FBS 출금이 5~6만 원대로 여러 건 있었어요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("복합 표기도 숫자 검증: '5만 8,970원' 통과, '6만 8,970원' 거절")
        void compoundVerified() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .weekHighlights(List.of(new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 6, 14), "기타", 58_970, "회식", "IMPULSE")))
                    .build();

            assertThat(renderer.verifyNumbers("회식 5만 8,970원이 나갔어요.", ctx)).isTrue();
            assertThat(renderer.verifyNumbers("회식 6만 8,970원이 나갔어요.", ctx)).isFalse();
        }
    }

    // ── "N만 원대" 범위 표현 (#111, exp2 23주차 오탐 사례) ──

    @Nested
    @DisplayName("'N만 원대' 범위 표현 — 원본이 그 만원 구간이면 허용")
    class ManWonRangeTest {

        private FeedbackContext ctxWith(long... amounts) {
            List<FeedbackRenderer.TransactionHighlight> hs = java.util.Arrays.stream(amounts)
                    .mapToObj(a -> new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 7, 10), "기타", a, null, null))
                    .toList();
            return contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .weekHighlights(hs)
                    .build();
        }

        @Test
        @DisplayName("66,700원 → '6만 원대', 45,900원 → '4만 원대' 통과 (10% 초과여도 구간 안이면 사실)")
        void rangeExpression_passes() {
            assertThat(renderer.verifyNumbers("세일 충동구매로 6만 원대가 한 번에 나갔어요.", ctxWith(66_700)))
                    .isTrue();
            assertThat(renderer.verifyNumbers("스트레스 해소로 쓴 4만원대 식대도 있었어요.", ctxWith(45_900)))
                    .isTrue();
        }

        @Test
        @DisplayName("구간 폭은 N의 끝자리 0 개수만큼: '70만 원대' = 70만~79만, '150만 원대' = 150만~159만 (exp3 38주차)")
        void rangeWidth_followsTrailingZeros() {
            assertThat(FeedbackRenderer.manWonRangeWidth(60_000)).isEqualTo(10_000);
            assertThat(FeedbackRenderer.manWonRangeWidth(160_000)).isEqualTo(10_000);
            assertThat(FeedbackRenderer.manWonRangeWidth(700_000)).isEqualTo(100_000);
            assertThat(FeedbackRenderer.manWonRangeWidth(1_000_000)).isEqualTo(1_000_000);
            assertThat(FeedbackRenderer.manWonRangeWidth(1_500_000)).isEqualTo(100_000);

            assertThat(renderer.verifyNumbers("격차를 70만 원대로 낮출 수 있어요.", ctxWith(725_938)))
                    .isTrue();
            assertThat(renderer.verifyNumbers("격차를 70만 원대로 낮출 수 있어요.", ctxWith(805_000)))
                    .isFalse();
            assertThat(renderer.verifyNumbers("150만 원대 지출이에요.", ctxWith(1_555_000)))
                    .isTrue();
            assertThat(renderer.verifyNumbers("150만 원대 지출이에요.", ctxWith(1_600_000)))
                    .isFalse();
        }

        @Test
        @DisplayName("구간 밖이면 거절: 45,900원 → '5만 원대' (만원 단위 올림 근사로는 통과하지 않음)")
        void outsideRange_rejected() {
            assertThat(renderer.verifyNumbers("5만 원대 식대가 있었어요.", ctxWith(45_900)))
                    .isFalse();
        }

        @Test
        @DisplayName("'원대'가 아닌 근사는 기존 10% 규칙: 45,900원 → '4만 원 정도' 거절 (12.9%)")
        void approximateNotRange_rejected() {
            assertThat(renderer.verifyNumbers("4만 원 정도 식대가 있었어요.", ctxWith(45_900)))
                    .isFalse();
        }

        @Test
        @DisplayName("'원 대비'·'원대비'는 범위 표현이 아님")
        void comparisonNotRange() {
            assertThat(renderer.extractMoneyMentions("100만원대비 4만원대 지출"))
                    .containsExactly(
                            new FeedbackRenderer.MoneyMention(1_000_000, false),
                            new FeedbackRenderer.MoneyMention(40_000, true));
        }

        @Test
        @DisplayName("이전 규칙(만원 단위 허용 끔)에서는 범위 표현도 허용하지 않음 — 측정 도구의 '새 규칙으로 통과' 구분 유지")
        void legacyRule_noRange() {
            assertThat(renderer.verifyNumbers("6만 원대가 나갔어요.", ctxWith(66_700), false))
                    .isFalse();
        }
    }

    // ── 배수 표기 (#111, exp1: 한 건 배수를 카테고리 전체에 붙인 표현이 주간 응답의 51%) ──

    @Nested
    @DisplayName("배수 표기 — 무엇의 배수인지 프롬프트에 명시")
    class MultiplierNotationTest {

        private String capturedUserPrompt(FeedbackContext ctx) {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("기록을 잘 남기고 계세요.");
            renderer.render(ctx);
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client).complete(anyString(), captor.capture());
            return captor.getValue();
        }

        @Test
        @DisplayName("프롬프트에 절약 액션 목록 대신 코드가 붙인다는 안내와 가장 큰 한 건이 들어간다 (#146)")
        void prompt_hidesActionsAndShowsLargest() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .savingsImpactWon(-300_000)
                    .actions(List.of(new ActionSummary("기타", 100_000, null, 1.0, 180_000)))
                    .weekHighlights(List.of(
                            new FeedbackRenderer.TransactionHighlight(
                                    java.time.LocalDate.of(2026, 5, 3), "식대", 130_000, null, null),
                            new FeedbackRenderer.TransactionHighlight(
                                    java.time.LocalDate.of(2026, 5, 4), "기타", 50_000, null, null)))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("[절약 액션] 마지막 문장은 시스템이 붙인다")
                    .contains("[이번 주 가장 큰 한 건] 식대 130,000원")
                    .doesNotContain("까지만 쓰기");
        }

        @Test
        @DisplayName("예산이 배분되지 않은 카테고리는 '평소 대비'로 표기하고, 평소 금액은 숫자 검증 허용값 (#141)")
        void overspend_vsUsualWording() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(
                            new FeedbackRenderer.CategoryOverspend(
                                    "기타", 180_000, 90_000, null, 5, java.util.Map.of(), 500_000),
                            new FeedbackRenderer.CategoryOverspend("식대", 70_000, 50_000, null, 3)))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("- 기타: 평소(직전 3개월 월평균 500,000원)보다 월말 예상 +180,000원")
                    .contains("- 식대: 월말 예상 초과 +70,000원");
            assertThat(renderer.verifyNumbers("기타는 평소 월 50만 원보다 18만 원 많아요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("초과의 큰 부분을 차지하는 이미 쓴 한 건은 줄이기가 아니라 다음 달 계획으로 잇게 안내하고, 그 금액은 숫자 검증 허용값 (#141)")
        void overspend_largestSingleLine() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(new FeedbackRenderer.CategoryOverspend(
                            "식대", 330_000, 90_000, null, 3, java.util.Map.of(), 0, 204_000, "리정원")))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("이번 달 큰 한 건: 리정원 204,000원")
                    .contains("줄이라고 하지 말고 다음 달 계획");
            assertThat(renderer.verifyNumbers("리정원 20만 원 한 건이 컸어요.", ctx)).isTrue();
        }

        @Test
        @DisplayName("남은 일수를 프롬프트에 주고, 남은 일수가 적은데 '월초'라고 쓰면 거절 (#141, #146 판정의 '아직 월초')")
        void period_remainingDaysAndEarlyMonthCheck() {
            FeedbackContext lateMonth = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .remainingDaysInMonth(5)
                    .build();
            FeedbackContext earlyMonth = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .remainingDaysInMonth(25)
                    .build();

            assertThat(capturedUserPrompt(lateMonth)).contains("- 이번 달 남은 일수: 5일");
            assertThat(renderer.verifyPeriod("아직 월초라 속도를 조절하면 돼요.", lateMonth)).isFalse();
            assertThat(renderer.verifyPeriod("이번 달 초반이라 여유가 있어요.", lateMonth)).isFalse();
            assertThat(renderer.verifyPeriod("월말에 50만 원 넘을 것 같아요.", lateMonth)).isTrue();
            assertThat(renderer.verifyPeriod("아직 월초라 속도를 조절하면 돼요.", earlyMonth)).isTrue();
        }

        @Test
        @DisplayName("월 마지막 날(남은 일수 0)도 정상 입력 — 프롬프트에 주고 '월초'는 거절, 남은 일수를 모르면(음수) 검사하지 않는다 (CodeRabbit)")
        void period_lastDayOfMonth() {
            FeedbackContext lastDay = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .remainingDaysInMonth(0)
                    .build();
            FeedbackContext unknown = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .remainingDaysInMonth(-1)
                    .build();

            assertThat(capturedUserPrompt(lastDay)).contains("- 이번 달 남은 일수: 0일");
            assertThat(renderer.verifyPeriod("아직 월초라 속도를 조절하면 돼요.", lastDay)).isFalse();
            assertThat(renderer.verifyPeriod("아직 월초라 속도를 조절하면 돼요.", unknown)).isTrue();
        }

        /** 보건 안경 9만·식대 족발 5.3만·의류 6.7만 원이 큰 한 건인 주 (#141 재측정 J037과 같은 재료). */
        private FeedbackContext largeSingleWeek(int remainingDays) {
            return contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .remainingDaysInMonth(remainingDays)
                    .overspendCategories(List.of(
                            new FeedbackRenderer.CategoryOverspend(
                                    "보건",
                                    129_313,
                                    90_000,
                                    null,
                                    1,
                                    java.util.Map.of(),
                                    0,
                                    90_000,
                                    "안경",
                                    java.time.LocalDate.of(2026, 7, 17),
                                    true),
                            new FeedbackRenderer.CategoryOverspend(
                                    "식대",
                                    119_176,
                                    124_200,
                                    null,
                                    7,
                                    java.util.Map.of(),
                                    0,
                                    53_000,
                                    "족발선생",
                                    java.time.LocalDate.of(2026, 7, 3),
                                    false),
                            new FeedbackRenderer.CategoryOverspend(
                                    "의류신발", 80_000, 67_000, null, 1, java.util.Map.of(), 0, 67_000, "세일")))
                    .build();
        }

        @Test
        @DisplayName("큰 한 건 줄에 날짜와 이번 주 포함 여부를 주고, '큰 부분'은 이 한 건에만 쓰라고 한다 (#162)")
        void largeSingle_promptHasDateAndScope() {
            assertThat(capturedUserPrompt(largeSingleWeek(12)))
                    .contains("이번 달 큰 한 건: 안경 90,000원 (7월 17일, 이번 주 지출에 포함됨)")
                    .contains("이번 달 큰 한 건: 족발선생 53,000원 (7월 3일, 이번 주 지출에 포함되지 않음)")
                    .contains("'큰 부분'은 이 한 건에만 쓰고")
                    .contains("이 날짜를 그대로 쓰고");
        }

        @Test
        @DisplayName("'큰 부분'에 이번 주 합계를 붙이면 거절 — #141 재측정 J037 문장 (#162)")
        void largeShare_rejectsWeekTotalAsShare() {
            FeedbackContext ctx = largeSingleWeek(12);

            assertThat(renderer.verifyLargeShare(
                            "보건에서 안경 9만 원, 식대에서 족발·카페 12만 4천 원, 의류에서 세일 구매 6만 7천 원이 이번 달 초과의 큰 부분이고요.", ctx))
                    .isFalse();
            // 큰 한 건 금액만 나열하면 통과
            assertThat(renderer.verifyLargeShare(
                            "보건에서 안경 9만 원, 식대에서 족발 5만 3천 원, 의류에서 세일 구매 6만 7천 원이 이번 달 초과의 큰 부분이에요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("'큰 부분' 앞 절이 서술어로 끝나면 그 금액은 주장에 묶지 않는다 — #141 J023·J053 구조 (#162)")
        void largeShare_previousClauseWithPredicateNotIncluded() {
            FeedbackContext ctx = largeSingleWeek(12);

            assertThat(renderer.verifyLargeShare(
                            "식대에서 큰 외식 한 건(57,500원)이 가장 컸고, 의류신발에서는 세일 구매 67,000원이 월말 초과의 큰 부분을 차지하고 있어요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("같은 절에 '초과'·'넘'이 있고 금액이 카테고리 초과액이면 허용 — 측정에서 나온 오탐 두 문장 (#162)")
        void largeShare_overspendAmountAllowedWhenSayingOverspend() {
            FeedbackContext ctx = largeSingleWeek(12); // 보건 초과 129,313원, 식대 초과 119,176원

            assertThat(renderer.verifyLargeShare("기타에서 월말 예상 초과 12만 9천 원의 큰 부분을 차지해요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyLargeShare("식대가 이번 달 예산을 11만 9천 원 넘을 것 같은데 이 한 건이 큰 부분이에요.", ctx))
                    .isTrue();
            // 초과를 말하지 않고 초과액과 비슷한 이번 주 합계를 '큰 부분'에 붙이면 계속 거절 (J037: 124,200원 ≈ 초과 119,176원)
            assertThat(renderer.verifyLargeShare("식대에서 족발·카페 12만 4천 원이 큰 부분이에요.", ctx))
                    .isFalse();
        }

        @Test
        @DisplayName("'이번 주'라고 밝힌 금액은 '큰 부분' 주장에 있어도 허용 — #141 J032 (판정 O) (#162)")
        void largeShare_explicitThisWeekAllowed() {
            FeedbackContext ctx = largeSingleWeek(12);

            assertThat(renderer.verifyLargeShare("식대 전체가 이번 주만 12만 4천 원이라 월말 초과의 가장 큰 부분을 차지해요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("남은 일수가 적은데 '이번 달 초'를 쓰면 거절, '이번 달 초과'는 시점이 아니다 — #141 J053 (#162)")
        void period_thisMonthEarly() {
            FeedbackContext late = largeSingleWeek(4);
            FeedbackContext early = largeSingleWeek(25);

            assertThat(renderer.verifyPeriod("기타에서 이번 달 초 액세서리 219,000원이 월말 초과의 큰 부분이에요.", late))
                    .isFalse();
            assertThat(renderer.verifyPeriod("이번 달 초과가 27만 원 예상돼요.", late)).isTrue();
            assertThat(renderer.verifyPeriod("이달 초에 쓴 액세서리가 컸어요.", late)).isFalse();
            assertThat(renderer.verifyPeriod("이번 달 초 액세서리 219,000원이 컸어요.", early))
                    .isTrue();
        }

        @Test
        @DisplayName("만족 톤: 초과 카테고리의 만족한 지출은 유지해도 괜찮다고 존중하되 줄인다면 횟수부터 (#141)")
        void tone_satisfiedKeepsChoice() {
            assertThat(capturedSystemPrompt(
                            contextBuilder().feedbackType(FeedbackType.ALERT).build()))
                    .contains("만족한 지출이라면 유지해도 괜찮지만, 줄인다면 횟수부터");
        }

        @Test
        @DisplayName("월말 결산도 예산 없는 카테고리는 평소 대비로 표기 (#141)")
        void monthEnd_vsUsualWording() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("이번 달 결산이에요.");
            renderer.renderMonthEnd(new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 8),
                    2_000_000,
                    1_800_000,
                    -200_000,
                    List.of(new FeedbackRenderer.CategoryResult("기타", 150_000, true)),
                    List.of(new FeedbackRenderer.CategoryResult("식대", 40_000))));
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client, atLeastOnce()).complete(anyString(), captor.capture());

            assertThat(captor.getAllValues().get(0))
                    .contains("- 기타: 평소(직전 3개월 월평균)보다 150,000원 더 씀")
                    .contains("- 식대: 예산보다 40,000원 덜 씀");
        }

        private String capturedSystemPrompt(FeedbackContext ctx) {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("기록을 잘 남기고 계세요.");
            renderer.render(ctx);
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client).complete(captor.capture(), anyString());
            return captor.getValue();
        }

        @Test
        @DisplayName("단발 이상치: 한 건 금액·평소 한 건 금액·이번 주 합계를 구분해 표기 (exp1 39주차 사례)")
        void singleTransaction_basisSpelledOut() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .anomaly(
                            "기타",
                            6.83,
                            117_830,
                            new FeedbackRenderer.AnomalyBasis(true, 94_000, 13_759, "오픈뱅킹출금 토스페이", 8))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("- 기타: 한 건 \"오픈뱅킹출금 토스페이\" 94,000원이 평소 기타 한 건 금액(최근 8주 한 건 중앙값 13,759원)의 6.8배 [한 건 배수]"
                            + " / 기타 이번 주 합계: 117,830원")
                    .doesNotContain("평소 대비 약");
        }

        @Test
        @DisplayName("추세 이상치: 최근 2주 주당 평균 vs 그 앞 4주 주당 평균으로 표기")
        void trend_basisSpelledOut() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .anomaly("식대", 1.8, 210_000, new FeedbackRenderer.AnomalyBasis(false, 180_000, 100_000, null))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("- 식대: 최근 2주 주당 평균 180,000원이 그 앞 4주 주당 평균(100,000원)의 1.8배 [주간 금액 배수]");
        }

        @Test
        @DisplayName("#159 리뷰: 그 앞 4주 지출이 없던 추세는 측정하지 않은 배수(기준 상수)를 보이지 않는다")
        void trend_zeroBaseline_noRatio() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .anomaly("교통", 1.4, 50_000, new FeedbackRenderer.AnomalyBasis(false, 22_650, 0, null))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("- 교통: 최근 2주 주당 평균 22,650원 — 그 앞 4주에는 지출 없음")
                    .doesNotContain("1.4배")
                    .doesNotContain("평소 대비 약");
        }

        @Test
        @DisplayName("기준 정보가 없으면(과거 거래 없음) 기존 표기 유지")
        void noBasis_legacyNotation() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .anomaly("기타", 6.83, 117_830, null)
                    .build();

            assertThat(capturedUserPrompt(ctx)).contains("- 기타: 평소 대비 약 6.8배 / 기타 이번 주 합계: 117,830원");
        }

        @Test
        @DisplayName("초과 카테고리 배율은 금액 기준임을 명시 (exp1 33주차 '외식 횟수가 1.7배' 사례)")
        void selfRatio_amountBasisSpelledOut() {
            CauseSignals cs = new CauseSignals(
                    1.7, "FREQUENCY", 0.8, 0.2, java.util.Map.of(), java.util.Map.of(), null, List.of(), false);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(new CategoryOverspend("식대", 191_731, 139_940, cs, 9)))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("(이번 주 금액이 최근 4주 주당 평균의 1.7배) — 원인: 횟수 증가")
                    .doesNotContain("과거 대비");
        }

        @Test
        @DisplayName("횟수: 초과 카테고리에 이번 주 건수, 잘린 메모 목록에 'N건 중 M건만 표시' (exp3 35주차 롯데월드 4건 → '3회')")
        void count_spelledOutAndTruncationLabeled() {
            List<com.planus.backend.domain.aifeedback.cause.MemoEvidence> memos = List.of(
                    new com.planus.backend.domain.aifeedback.cause.MemoEvidence(
                            java.time.LocalDate.of(2026, 10, 2), 29_150, "체크카드 롯데월드"),
                    new com.planus.backend.domain.aifeedback.cause.MemoEvidence(
                            java.time.LocalDate.of(2026, 10, 2), 29_150, "체크카드 롯데월드"),
                    new com.planus.backend.domain.aifeedback.cause.MemoEvidence(
                            java.time.LocalDate.of(2026, 10, 2), 29_150, "체크카드 롯데월드"),
                    new com.planus.backend.domain.aifeedback.cause.MemoEvidence(
                            java.time.LocalDate.of(2026, 10, 2), 29_150, "체크카드 롯데월드"));
            CauseSignals cs =
                    new CauseSignals(11.1, "BOTH", 0.5, 0.5, java.util.Map.of(), java.util.Map.of(), null, memos, true);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(new CategoryOverspend("오락문화", 25_691, 116_600, cs, 4)))
                    .anomaly("오락문화", 14.6, 116_600, new FeedbackRenderer.AnomalyBasis(true, 29_150, 2_000, "체크카드 롯데월드"))
                    .anomalyWeeklyCount(4)
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("(이번 주 지출 116,600원, 4건)")
                    .contains("메모 (이번 주 4건 중 3건만 표시):")
                    .contains("/ 오락문화 이번 주 합계: 116,600원 (4건)");
        }

        @Test
        @DisplayName("묶인 메모는 '× N건'으로 표기하고, 묶음이 이번 주 건수를 모두 덮으면 잘림 표기 없음")
        void groupedMemo_countSuffix_noTruncationLabel() {
            CauseSignals cs = new CauseSignals(
                    11.1,
                    "BOTH",
                    0.5,
                    0.5,
                    java.util.Map.of(),
                    java.util.Map.of(),
                    null,
                    List.of(new com.planus.backend.domain.aifeedback.cause.MemoEvidence(
                            java.time.LocalDate.of(2026, 10, 2), 29_150, "체크카드 롯데월드", 4)),
                    true);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(new CategoryOverspend("오락문화", 25_691, 116_600, cs, 4)))
                    .build();

            assertThat(capturedUserPrompt(ctx))
                    .contains("[2026-10-02] \"체크카드 롯데월드\" (29,150원 × 4건)")
                    .contains("  메모:\n")
                    .doesNotContain("건만 표시");
        }

        @Test
        @DisplayName("주목 거래: 자르기 전에 묶음 — 롯데월드 4건이 상위 5건 제한에 잘려 '× 3건'이 되지 않음")
        void highlights_groupedBeforeLimit() {
            java.time.LocalDate d = java.time.LocalDate.of(2026, 10, 2);
            List<FeedbackRenderer.TransactionHighlight> raw = new java.util.ArrayList<>();
            raw.add(new FeedbackRenderer.TransactionHighlight(d, "기타", 185_150, "토스 후불결제", "NECESSARY"));
            raw.add(new FeedbackRenderer.TransactionHighlight(d, "식대", 39_500, "비에이치씨", "SATISFIED"));
            for (int i = 0; i < 4; i++) {
                raw.add(new FeedbackRenderer.TransactionHighlight(d, "오락문화", 29_150, "체크카드 롯데월드", "SATISFIED"));
            }
            raw.add(new FeedbackRenderer.TransactionHighlight(d, "기타", 25_000, "토스페이", "NECESSARY"));
            raw.add(new FeedbackRenderer.TransactionHighlight(d, "기타", 10_000, "카카오페이", "NECESSARY"));

            List<FeedbackRenderer.TransactionHighlight> top =
                    FeedbackRenderer.TransactionHighlight.groupIdenticalTopN(raw, 5);

            assertThat(top).hasSize(5);
            assertThat(top).anySatisfy(h -> {
                assertThat(h.memo()).isEqualTo("체크카드 롯데월드");
                assertThat(h.count()).isEqualTo(4);
            });
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .weekHighlights(top)
                    .build();
            assertThat(capturedUserPrompt(ctx)).contains("오락문화 29,150원 × 4건 \"체크카드 롯데월드\"");
        }

        @Test
        @DisplayName("묶음 합계(금액 × 건수)를 LLM이 써도 숫자 검증 통과")
        void groupedTotal_allowedInVerification() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .weekHighlights(List.of(new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 10, 3), "기타", 10_000, "카카오페이", "NECESSARY", 2)))
                    .build();

            assertThat(renderer.verifyNumbers("카카오페이 10,000원 두 건, 합계 20,000원이 나갔어요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("절약 액션에 없는 초과 카테고리에 '[절약 액션 대상 아님]' 표시 (exp5 33주차: 만족 소비라 제외된 식대 절약액을 지어냄)")
        void overspendWithoutAction_marked() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(
                            new CategoryOverspend("식대", 191_731, 139_940, null, 9),
                            new CategoryOverspend("기타", 204_821, 58_250, null, 4)))
                    .actions(List.of(new ActionSummary("기타", 73_932, null, 0.5)))
                    .build();

            String prompt = capturedUserPrompt(ctx);
            assertThat(prompt).contains("- 식대: 월말 예상 초과 +191,731원 (이번 주 지출 139,940원, 9건) [절약 액션 대상 아님]");
            assertThat(prompt).contains("- 기타: 월말 예상 초과 +204,821원 (이번 주 지출 58,250원, 4건)\n");
        }

        @Test
        @DisplayName("초과 카테고리 금액은 '월말 예상 초과'로 표기 — 누적으로 표기하면 월초에 '이미 51만 원 누적'이라고 씀 (#122 실험 0, 39주차)")
        void overspend_labeledAsProjection() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(new CategoryOverspend("기타", 512_900, 117_830, null, 5)))
                    .build();

            String prompt = capturedUserPrompt(ctx);
            assertThat(prompt).contains("- 기타: 월말 예상 초과 +512,900원 (이번 주 지출 117,830원, 5건)");
            assertThat(prompt).doesNotContain("누적");
        }

        @Test
        @DisplayName("감정 태그는 한국어로 표기 — 영문 코드가 있으면 'SATISFIED 태그'처럼 그대로 노출 (#122 실험 0, 7/68)")
        void emotionTags_renderedInKorean() {
            CauseSignals cs = new CauseSignals(
                    null,
                    "FREQUENCY",
                    1.0,
                    0.0,
                    java.util.Map.of("SATISFIED", 3L, "STRESS_RELIEF", 1L),
                    java.util.Map.of("SATISFIED", 30_000L, "STRESS_RELIEF", 5_000L),
                    null,
                    List.of(),
                    false);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .weekEmotion(new FeedbackRenderer.WeekEmotionSummary(
                            java.util.Map.of("NECESSARY", 2L, "REGRET", 1L),
                            java.util.Map.of("NECESSARY", 20_000L, "REGRET", 2_000L),
                            0L))
                    .overspendCategories(List.of(new CategoryOverspend("식대", 50_000, 35_000, cs, 4)))
                    .anomaly("기타", 6.5, 117_830, new FeedbackRenderer.AnomalyBasis(true, 94_000, 14_355, "토스페이"))
                    .anomalyEmotion("NECESSARY")
                    .weekHighlights(List.of(new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 10, 2), "기타", 94_000, "토스페이", "IMPULSE")))
                    .build();

            String prompt = capturedUserPrompt(ctx);
            assertThat(prompt)
                    .contains("- 필요 2건 / 20,000원")
                    .contains("- 후회 1건 / 2,000원")
                    .contains("만족 3건/30,000원")
                    .contains("스트레스 해소 1건/5,000원")
                    .contains(", 감정: 필요")
                    .contains("\"토스페이\" (충동)");
            assertThat(prompt).doesNotContainPattern("NECESSARY|SATISFIED|IMPULSE|STRESS_RELIEF|REGRET");
        }

        @Test
        @DisplayName("체념 표현은 거절 — 사용자 판정 (#122 실험 3, 30주차 '이번 달은 있는 그대로 받아들이고')")
        void resignedTone_rejected() {
            assertThat(renderer.verifyTone("이번 달은 있는 그대로 받아들이고 9월부터 기타 예산을 조정해보세요."))
                    .isFalse();
            assertThat(renderer.verifyTone("이번 달 안에 다 메우긴 어렵지만 다음 달엔 줄여봐요.")).isFalse();
            assertThat(renderer.verifyTone("남은 기간이 16일이라 다 메우긴 어려워 보여요.")).isFalse(); // 실험 4 19주차
            assertThat(renderer.verifyTone("이번 달 안에 메우기는 어려울 것 같아요.")).isFalse();
            assertThat(renderer.verifyTone("기타에서 9,718원 줄이면 월말 초과가 22만 원대로 줄어요. 다음 달엔 기타 예산을 조정해보세요."))
                    .isTrue();
        }

        @Test
        @DisplayName("체념 표현이 있으면 재시도하고, 다음 응답을 사용")
        void resignedTone_retried() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString()))
                    .thenReturn("이번 달은 받아들이고 다음 달을 준비해봐요.")
                    .thenReturn("다음 달엔 기타 지출을 미리 정해두면 좋겠어요.");

            FeedbackRenderer.Rendered out = renderer.render(contextBuilder().build());

            assertThat(out.text()).isEqualTo("다음 달엔 기타 지출을 미리 정해두면 좋겠어요.");
            verify(client, org.mockito.Mockito.times(2)).complete(anyString(), anyString());
        }

        @Test
        @DisplayName("내부 용어 '절약 액션'·'페이싱'·'태그'·영문 감정 이름 거절 — 사용자 판정 (#122 실험 6, #140 규칙 I)")
        void bannedWording_rejected() {
            assertThat(renderer.verifyWording("기타와 식료품에서 절약 액션을 모두 지켜도 초과가 남아요."))
                    .isFalse();
            assertThat(renderer.verifyWording("모두 만족 태그라 괜찮아요.")).isFalse();
            assertThat(renderer.verifyWording("필요 지출로 태그하셨으니 불가피했어요.")).isFalse();
            assertThat(renderer.verifyWording("모두 NECESSARY로 기록됐어요.")).isFalse();
            assertThat(renderer.verifyWording("보통 때 페이싱(102%)보다 아껴 썼어요.")).isFalse();
            assertThat(renderer.verifyWording("모두 만족한 지출이라 괜찮아요.")).isTrue();
            assertThat(renderer.verifyWording("기타에서 27만 원 줄이면 월말 초과가 36만 원으로 줄어요."))
                    .isTrue();
        }

        @Test
        @DisplayName("'각각' 금액은 카테고리마다 맞아야 통과 (#122 실험 6, 18주차 '식료품과 오락문화에서 각각 2~3만 원씩')")
        void eachAmount_checkedPerCategory() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(
                            new CategoryOverspend("식료품", 29_675, 17_900, null, 3),
                            new CategoryOverspend("오락문화", 14_143, 18_000, null, 7)))
                    .build();

            assertThat(renderer.verifyEach("식료품과 오락문화에서 각각 2~3만 원씩 초과될 수 있어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyEach("식료품과 오락문화가 각각 1~3만 원 정도 넘을 것 같아요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyEach("식료품과 오락문화에서 각각 29,675원, 14,143원 넘을 것 같아요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyEach("식료품은 3만 원, 오락문화는 1만 원 정도 넘을 것 같아요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("비율이 줄었다고 쓰면 거절 (#122 실험 8, 21주차)")
        void rateDown_rejected() {
            assertThat(renderer.verifyWording("전주보다 14만 원 줄이면서 이번 달 예산의 104%까지 내려왔어요."))
                    .isFalse();
            assertThat(renderer.verifyWording("이맘때 142% 쓰던 패턴이 지금은 113%로 줄었어요."))
                    .isFalse();
        }

        @Test
        @DisplayName("'이번 주' 문장의 예산 비율은 '지금까지·누적·월말'이 붙거나 이번 주 지출 비율일 때만 통과 (#144, #140 규칙 A)")
        void weekRate_onlyWeekShareOrQualified() {
            // 이번 주 395,231원 / 가용예산 1,000,000원 = 40%, 누적 15%, 이대로면 월말 141%
            FeedbackContext ctx = contextBuilder()
                    .weekTotalWon(395_231)
                    .availableBudgetWon(1_000_000)
                    .predictedMonthEndWon(1_410_000)
                    .pacing(new com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult(
                            0.15,
                            0.19,
                            0.79,
                            null,
                            3,
                            com.planus.backend.domain.aifeedback.core.PacingComparator.PacingDisplay.MEDIAN,
                            null,
                            null))
                    .build();

            // 누적 비율을 이번 주에 붙임 — 205609a에서 허용했던 표현 (그 주의 15%는 누적, #140)
            assertThat(renderer.verifyRate("이번 주는 이번 달 예산의 15%를 써서 평소보다 느린 속도예요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyRate("이번 주 39만 원을 쓰면서 이번 달 예산의 15%를 썼어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyRate("이번 주 28만 9천 원을 쓰면서 예산의 109%를 사용했어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyRate("이번 주는 289,142원을 써서 예산을 109% 사용했어요.", ctx))
                    .isFalse();
            // 이번 주 지출 비율이면 통과
            assertThat(renderer.verifyRate("이번 주는 이번 달 예산의 40%를 썼어요.", ctx)).isTrue();
            assertThat(renderer.verifyRate("이번 주는 예산의 41%를 썼어요.", ctx)).isTrue(); // 반올림 ±1
            // 누적·월말임을 밝히면 통과
            assertThat(renderer.verifyRate("이번 주는 39만 원을 써서 지금까지 이번 달 예산의 15%를 썼어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyRate("이번 주 총 291,540원을 쓰셨는데, 이대로면 월말엔 예산의 141%를 써서 멀어질 것 같아요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyRate("이번 주는 전주보다 7만 원 덜 썼어요. 지금까지 예산의 70%를 썼어요.", ctx))
                    .isTrue(); // 다른 문장 ('이번 주' 없음)
            // 누적·월말을 밝혀도 숫자가 틀리면 거절 (리뷰 지적: 수식어만 보고 건너뛰던 문제)
            assertThat(renderer.verifyRate("이번 주는 39만 원을 써서 지금까지 이번 달 예산의 57%를 썼어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyRate("이번 주에도 많이 써서 이대로면 월말엔 예산의 160%예요.", ctx))
                    .isFalse();
            // 소수·공백 표기도 같은 기준
            assertThat(renderer.verifyRate("이번 주는 이번 달 예산의 15.0%를 썼어요.", ctx)).isFalse();
            assertThat(renderer.verifyRate("이번 주는 이번 달 예산의 40.0 %를 썼어요.", ctx)).isTrue();
            // 숫자로 바꿀 수 없는 비율은 예외 대신 검증 실패
            assertThat(renderer.verifyRate("이번 주는 예산의 9223372036854775808999%를 썼어요.", ctx))
                    .isFalse();
        }

        @Test
        @DisplayName("초과 예상인데 '예산 안에서 잘', 초과 문장의 'N원 넘게'가 실제보다 크면 거절 (#122 실험 8, 26·24주차)")
        void contradictingFacts_rejected() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .savingsImpactWon(-278_982)
                    .overspendCategories(List.of(new CategoryOverspend("식대", 119_176, 124_200, null, 7)))
                    .build();

            assertThat(renderer.verifyFacts("이번 주는 예산 안에서 잘 쓰고 계세요 👍", ctx)).isFalse();
            assertThat(renderer.verifyFacts("식대도 이번 주 7건으로 12만 원 넘게 초과될 것 같아요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyFacts("식대도 11만 원 넘게 초과될 것 같아요.", ctx)).isTrue();
            assertThat(renderer.verifyFacts("월말 초과가 27만 원 넘게 예상돼요.", ctx)).isTrue();
            assertThat(renderer.verifyFacts("식대에서 이번 주 12만 원 넘게 썼어요.", ctx)).isTrue(); // 초과 문장 아님
        }

        @Test
        @DisplayName("월말 예상 사용 비율과 '전체 월말 예상 초과' 이름 표시 (#122 실험 8, 31·27주차)")
        void projectedRateAndTotalLabel() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(1_358_038)
                    .savingsImpactWon(-358_038)
                    .pacing(new com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult(
                            0.30,
                            0.20,
                            1.5,
                            null,
                            3,
                            com.planus.backend.domain.aifeedback.core.PacingComparator.PacingDisplay.MEDIAN,
                            null,
                            null))
                    .build();

            String prompt = capturedUserPrompt(ctx);
            assertThat(prompt).contains("- 이대로면 월말엔 예산의 136%\n");
            assertThat(prompt).contains("358,038원 멀어짐 (= 전체 월말 예상 초과.");
        }

        @Test
        @DisplayName("재시도 때 거절 이유를 프롬프트에 붙인다 (#122 실험 9: 같은 오류 3번 반복 → 폴백)")
        void retry_includesRejectionReason() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString()))
                    .thenReturn("모두 만족 태그가 붙은 지출이에요.")
                    .thenReturn("다음 달엔 기타 지출을 미리 정해두면 좋겠어요.");

            FeedbackRenderer.Rendered out = renderer.render(contextBuilder().build());

            assertThat(out.text()).isEqualTo("다음 달엔 기타 지출을 미리 정해두면 좋겠어요.");
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client, times(2)).complete(anyString(), captor.capture());
            assertThat(captor.getAllValues().get(0)).doesNotContain("직전 답변이 거절된 이유");
            assertThat(captor.getAllValues().get(1)).contains("[직전 답변이 거절된 이유: 내부 용어·기간 표기]");
        }

        @Test
        @DisplayName("예산 사용 비율 줄: '지금까지 이번 달 예산의 N%' + 평소 대비 속도")
        void pacingLine_currentFirstWithSpeed() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .pacing(new com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult(
                            1.04,
                            1.37,
                            0.76,
                            null,
                            3,
                            com.planus.backend.domain.aifeedback.core.PacingComparator.PacingDisplay.MEDIAN,
                            null,
                            null))
                    .build();

            assertThat(capturedUserPrompt(ctx)).contains("- 지금까지 이번 달 예산의 104%를 씀 (보통 이맘때는 137% — 평소보다 느린 속도)\n");
        }

        @Test
        @DisplayName("'N원 넘게' 하한 검사는 초과 금액에만 — 같은 문장의 이번 주 지출액은 제외 (PR 리뷰)")
        void atLeast_onlyForOverspendAmounts() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .savingsImpactWon(-100_000)
                    .overspendCategories(List.of(new CategoryOverspend("기타", 80_000, 310_000, null, 5)))
                    .build();

            assertThat(renderer.verifyFacts("이번 주 30만 원 넘게 썼고, 월말 초과는 10만 원으로 예상돼요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyFacts("이번 주 30만 원 넘게 쓰면서 월말 초과는 10만 원으로 예상돼요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyFacts("이대로면 월말에 30만 원 넘게 초과할 것 같아요.", ctx))
                    .isFalse();
        }

        @Test
        @DisplayName("남는 초과액을 절약 금액으로 권하면 거절 — 절약 금액은 그 카테고리의 액션 금액과 대조 (PR 리뷰)")
        void savingsAmount_mustMatchActionReduction() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .savingsImpactWon(-200_000)
                    .actions(List.of(new ActionSummary("기타", 50_000, null, 0.5)))
                    .build();

            assertThat(renderer.verifySavingsAmounts("기타에서 150,000원을 줄여보세요.", ctx))
                    .isFalse();
            assertThat(renderer.verifySavingsAmounts("기타에서 5만 원 줄이면 월말 초과가 20만 원에서 15만 원으로 줄어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyNumbers("기타에서 5만 원 줄이면 월말 초과가 20만 원에서 15만 원으로 줄어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifySavingsAmounts("남은 기간 50,000원만 아끼면 초과가 150,000원으로 낮아져요.", ctx))
                    .isTrue();
        }

        @Test
        @DisplayName("여러 카테고리를 함께 말하면 그 카테고리들의 액션 합과 대조")
        void savingsAmount_multipleCategoriesUseSum() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .savingsImpactWon(-500_013)
                    .actions(List.of(
                            new ActionSummary("교통", 2_362, null, 0.5),
                            new ActionSummary("의류신발", 5_386, null, 0.5),
                            new ActionSummary("기타", 18_118, null, 0.5)))
                    .build();

            assertThat(renderer.verifySavingsAmounts("교통·의류신발·기타에서 총 25,866원 줄이면 초과가 줄어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifySavingsAmounts("기타에서 25,866원 줄이면 초과가 줄어요.", ctx))
                    .isFalse();
        }

        @Test
        @DisplayName("모르는 감정 코드는 그대로 둔다")
        void emotionLabel_unknownKept() {
            assertThat(FeedbackRenderer.emotionLabel("CALM")).isEqualTo("CALM");
            assertThat(FeedbackRenderer.emotionLabel(null)).isNull();
        }

        @Test
        @DisplayName("절약 액션이 없는 주는 '[절약 액션] 없음' 명시 (exp5 17주차: '월 5~10만 원 아낄 수' 지어냄)")
        void noActions_explicitlyStated() {
            FeedbackContext ctx =
                    contextBuilder().feedbackType(FeedbackType.ALERT).build();

            assertThat(capturedUserPrompt(ctx)).contains("[절약 액션] 없음 — 절약 금액이나 절약 효과(원)를 제시하지 말 것");
            assertThat(capturedSystemPrompt(ctx)).contains("줄이기를 권하더라도 금액을 붙이지 않는다");
        }

        @Test
        @DisplayName("월말 결산 규칙: 개선 제안에 금액·절약 효과를 붙이지 않음 (exp2·3 3월 결산 '월 15만 원 아낄 수')")
        void monthEnd_noSavingsAmountRule() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("이번 달 결산이에요.");
            renderer.renderMonthEnd(new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 3), 1_940_547, 1_000_000, -940_547, List.of(), List.of()));

            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client).complete(captor.capture(), anyString());
            assertThat(captor.getValue()).contains("제안에는 금액(원)이나 절약 효과를 붙이지 않는다");
        }

        @Test
        @DisplayName("거래처별 건수 줄 — 카테고리 건수를 결제 수단에 붙이지 않도록 (exp7 34주차 '토스페이·카카오페이 7건')")
        void merchantCounts_line() {
            java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
            counts.put("카카오페이", 3);
            counts.put("토스페이", 3);
            counts.put("네이버페이결제", 1);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(new CategoryOverspend("기타", 346_563, 141_742, null, 7, counts)))
                    .build();

            assertThat(capturedUserPrompt(ctx)).contains("  거래처별: 카카오페이 3건, 토스페이 3건, 네이버페이결제 1건\n");
            assertThat(capturedSystemPrompt(ctx)).contains("'거래처별' 표기의 숫자를 그대로 쓴다");
        }

        @Test
        @DisplayName("거래처가 5곳을 넘으면 상위 5곳 + '외 N건', 이번 주 1건이면 거래처 줄 생략")
        void merchantCounts_limitAndSingle() {
            java.util.Map<String, Integer> many = new java.util.LinkedHashMap<>();
            many.put("토스페이", 5);
            many.put("KOCES_하남하머니", 2);
            many.put("네이버페이결제", 2);
            many.put("쿠팡", 1);
            many.put("스마트로_대표비인증", 1);
            many.put("네이버페이충전", 1);
            many.put("키오스크_KICC_1", 1);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(
                            new CategoryOverspend("기타", 1_006_344, 550_850, null, 13, many),
                            new CategoryOverspend("교통", 27_100, 14_000, null, 1, java.util.Map.of("카카오T일반택시", 1))))
                    .build();

            String prompt = capturedUserPrompt(ctx);
            assertThat(prompt)
                    .contains("  거래처별: 토스페이 5건, KOCES_하남하머니 2건, 네이버페이결제 2건, 쿠팡 1건, 스마트로_대표비인증 1건 외 2건\n")
                    .doesNotContain("거래처별: 카카오T일반택시");
        }

        @Test
        @DisplayName("목록이 잘리지 않으면 기존 '메모:' 표기")
        void count_notTruncated_plainMemoHeader() {
            List<com.planus.backend.domain.aifeedback.cause.MemoEvidence> memos =
                    List.of(new com.planus.backend.domain.aifeedback.cause.MemoEvidence(
                            java.time.LocalDate.of(2026, 7, 5), 14_000, "체크카드 카카오T일반택시"));
            CauseSignals cs =
                    new CauseSignals(null, null, 0, 0, java.util.Map.of(), java.util.Map.of(), null, memos, true);
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .overspendCategories(List.of(new CategoryOverspend("교통", 27_100, 14_000, cs, 1)))
                    .build();

            assertThat(capturedUserPrompt(ctx)).contains("  메모:\n").doesNotContain("건만 표시");
        }

        @Test
        @DisplayName("주목 거래는 일부 목록임을 명시 + 시스템 규칙에 '목록 줄 수를 횟수로 쓰지 않음'")
        void highlightsLabeledAndCountRule() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .weekHighlights(List.of(new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 10, 2), "오락문화", 29_150, "체크카드 롯데월드", "SATISFIED")))
                    .build();

            assertThat(capturedUserPrompt(ctx)).contains("[이번 주 주목 거래 — 금액 상위 일부, 전체 목록 아님]");
            assertThat(capturedSystemPrompt(ctx)).contains("목록 줄 수를 세어 횟수로 쓰지 않는다");
        }

        @Test
        @DisplayName("시스템 프롬프트: 말투·구조 블록이 숫자 규칙보다 앞에 있고, 숫자 개수 제한과 높임 어미 금지를 담는다 (#132)")
        void systemPrompt_toneComesFirst() {
            FeedbackContext ctx =
                    contextBuilder().feedbackType(FeedbackType.ALERT).build();

            String system = capturedSystemPrompt(ctx);

            assertThat(system.indexOf("[말투와 구조")).isGreaterThanOrEqualTo(0);
            assertThat(system.indexOf("[말투와 구조")).isLessThan(system.indexOf("[숫자·사실 규칙"));
            assertThat(system)
                    .contains("문장은 최대 3개")
                    .contains("반말('~했어', '~하자')은 쓰지 않는다")
                    .contains("이번 주 총지출 외에 꼭 필요한 2개만")
                    .contains("첫 문장은 반드시 이번 주 총지출과 직전 4주 평균 대비로 시작한다")
                    .contains("'쓰셔서', '~하시며' 같은 높임 어미")
                    .contains("나쁜 예:")
                    .contains("좋은 예:");
        }

        @Test
        @DisplayName("월말 시스템 프롬프트: 상투적 격려 금지, 숫자 2개 이내 (#132)")
        void monthEndSystemPrompt_tone() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("이번 달 결산이에요.");
            renderer.renderMonthEnd(new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 3), 1_940_547, 1_000_000, -940_547, List.of(), List.of()));

            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client).complete(captor.capture(), anyString());
            assertThat(captor.getValue())
                    .contains("[말투와 구조")
                    .contains("문장은 최대 4개")
                    .contains("반말('~했어', '~하자')은 쓰지 않는다")
                    .contains("숫자는 2개 이내")
                    .contains("상투적인 격려는 쓰지 않는다")
                    .contains("제안에는 금액(원)이나 절약 효과를 붙이지 않는다");
        }

        @Test
        @DisplayName("시스템 규칙: 배수의 대상 명시 + 반올림은 허용하되 실제 값에서 벗어나지 않게")
        void systemPrompt_multiplierRules() {
            FeedbackContext ctx =
                    contextBuilder().feedbackType(FeedbackType.ALERT).build();

            assertThat(capturedSystemPrompt(ctx))
                    .contains("'한 건' 배수는 그 거래에만 붙이고")
                    .contains("'6배쯤'처럼 반올림해서 쉽게 말해도 되지만")
                    .doesNotContain("소수 첫째 자리까지 그대로 쓴다")
                    .contains("한 건 배수에 쓰지 않는다")
                    .contains("사용자에게 보이는 문장에 쓰지 않는다")
                    .doesNotContain("MTD")
                    .contains("특정 결제 수단이나 거래처의 건수로 바꿔 쓰지 않는다");
        }

        @Test
        @DisplayName("프롬프트에 추가된 기준 금액(평소 한 건 금액)을 LLM이 언급해도 숫자 검증 통과")
        void basisAmounts_allowedInVerification() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .anomaly(
                            "기타", 6.83, 117_830, new FeedbackRenderer.AnomalyBasis(true, 94_000, 13_759, "오픈뱅킹출금 토스페이"))
                    .build();

            assertThat(renderer.verifyNumbers("토스페이 94,000원 한 건이 평소 한 건(13,759원)의 6.8배였어요.", ctx))
                    .isTrue();
        }
    }

    // ── 측정 도구(LlmRenderMeter) 판정 검증 (#111) ──

    @Nested
    @DisplayName("LlmRenderMeter — 실제 렌더러 동작 기준 판정")
    class LlmRenderMeterTest {

        private static final String MATCH = "예상 지출 800,000원이에요.";
        private static final String MISMATCH = "예상 지출 900,000원이에요."; // 12.5% 오차 → 거절

        private final LlmRenderMeter meter = new LlmRenderMeter();

        /** 응답을 순서대로 돌려주는 가짜 LLM. RuntimeException 원소는 던진다. */
        private LlmClient scripted(Object... answers) {
            java.util.Iterator<Object> it = List.of(answers).iterator();
            return (system, user) -> {
                Object next = it.next();
                if (next instanceof RuntimeException e) throw e;
                return (String) next;
            };
        }

        private void renderOnce(LlmClient stub, String label) {
            when(llmProvider.getIfAvailable()).thenReturn(meter.wrap(stub));
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(800_000)
                    .build();
            meter.begin();
            Rendered result = renderer.render(ctx);
            meter.end(result.text(), label);
        }

        @Test
        @DisplayName("첫 문장만 코드로 보정한 응답은 템플릿 폴백이 아니라 '첫 문장 보정'으로 센다 (#144 리뷰)")
        void firstSentenceCorrection_countedSeparately() {
            String noTotal = "기타에서 큰 결제 한 건이 가장 컸어요.";
            when(llmProvider.getIfAvailable()).thenReturn(meter.wrap(scripted(noTotal, noTotal, noTotal)));
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .availableBudgetWon(1_000_000)
                    .weekTotalWon(185_533)
                    .build();
            meter.begin();
            Rendered result = renderer.render(ctx);
            meter.end(result.text(), "제36주차");

            assertThat(result.text()).isEqualTo("이번 주는 185,533원을 썼어요. " + noTotal);
            assertThat(meter.firstSentenceCorrected()).isEqualTo(1);
            assertThat(meter.fallbackVerify()).isZero();
            assertThat(meter.acceptedLines()).singleElement().asString().contains("| 첫 문장 보정]");
        }

        @Test
        @DisplayName("1차 응답이 검증 통과 → 1차 통과, 거절 0")
        void firstAttemptPass() {
            renderOnce(scripted(MATCH), "case");

            assertThat(meter.passedAt(1)).isEqualTo(1);
            assertThat(meter.totalCalls()).isEqualTo(1);
            assertThat(meter.rejectedCount()).isZero();
            assertThat(meter.fallbackVerify() + meter.fallbackError()).isZero();
        }

        @Test
        @DisplayName("불일치 2회 후 3차 통과 → 3차 통과, 거절 2")
        void thirdAttemptPass() {
            renderOnce(scripted(MISMATCH, MISMATCH, MATCH), "case");

            assertThat(meter.passedAt(3)).isEqualTo(1);
            assertThat(meter.passedAt(1)).isZero();
            assertThat(meter.totalCalls()).isEqualTo(3);
            assertThat(meter.rejectedCount()).isEqualTo(2);
            assertThat(meter.responses()).isEqualTo(3);
        }

        @Test
        @DisplayName("3회 모두 불일치 → 검증 실패 폴백, 거절 3")
        void allMismatch_verifyFallback() {
            renderOnce(scripted(MISMATCH, MISMATCH, MISMATCH), "case");

            assertThat(meter.fallbackVerify()).isEqualTo(1);
            assertThat(meter.fallbackError()).isZero();
            assertThat(meter.llmTextUsed()).isZero();
            assertThat(meter.rejectedCount()).isEqualTo(3);
        }

        @Test
        @DisplayName("LLM 예외 → 오류 폴백, 응답·거절 0")
        void exception_errorFallback() {
            renderOnce(scripted(new RuntimeException("timeout")), "case");

            assertThat(meter.fallbackError()).isEqualTo(1);
            assertThat(meter.fallbackVerify()).isZero();
            assertThat(meter.totalCalls()).isEqualTo(1);
            assertThat(meter.responses()).isZero();
            assertThat(meter.rejectedCount()).isZero();
        }

        @Test
        @DisplayName("빈 응답 → 재시도 없이 오류 폴백, 빈 응답은 거절로 세지 않음")
        void blankResponse_errorFallback() {
            renderOnce(scripted(""), "case");

            assertThat(meter.fallbackError()).isEqualTo(1);
            assertThat(meter.totalCalls()).isEqualTo(1);
            assertThat(meter.rejectedCount()).isZero();
        }

        @Test
        @DisplayName("1차 불일치 후 예외 → 오류 폴백, 1차 응답은 거절로 집계")
        void mismatchThenException_errorFallbackWithOneRejected() {
            renderOnce(scripted(MISMATCH, new RuntimeException("timeout")), "case");

            assertThat(meter.fallbackError()).isEqualTo(1);
            assertThat(meter.totalCalls()).isEqualTo(2);
            assertThat(meter.rejectedCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("반복 렌더 라벨에 반복 번호와 최종 결과가 붙는다")
        void rejectedLineContainsRepAndOutcome() {
            when(llmProvider.getIfAvailable()).thenReturn(meter.wrap(scripted(MISMATCH, MATCH)));
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(800_000)
                    .build();
            meter.begin();
            Rendered result = renderer.render(ctx);
            meter.end(result.text(), "제18주차", 2);

            assertThat(meter.rejectedLines()).containsExactly("[제18주차 r2 / 시도 1 | 최종: 2차 통과] " + MISMATCH);
            assertThat(meter.acceptedLines()).containsExactly("[제18주차 r2 / 시도 2] " + MATCH);
        }

        @Test
        @DisplayName("이전 규칙으로는 거절되고 새 규칙(만원 단위)으로만 통과한 응답에 표시가 붙는다")
        void passedOnlyByNewRule_tagged() {
            String floorExpr = "예상 지출이 11만 원 넘게 나올 것 같아요."; // 117,266원의 만원 단위 내림 (6.2%)
            String exact = "예상 지출이 117,266원 나올 것 같아요.";
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .predictedMonthEndWon(117_266)
                    .build();

            for (String answer : List.of(floorExpr, exact)) {
                when(llmProvider.getIfAvailable()).thenReturn(meter.wrap(scripted(answer)));
                meter.begin(LlmRenderMeter.legacyRule(renderer, ctx));
                Rendered result = renderer.render(ctx);
                meter.end(result.text(), "case");
            }

            assertThat(meter.passedAt(1)).isEqualTo(2);
            assertThat(meter.passedOnlyByNewRule()).isEqualTo(1);
            assertThat(meter.acceptedLines())
                    .containsExactly("[case / 시도 1 | 새 규칙으로 통과] " + floorExpr, "[case / 시도 1] " + exact);
        }

        @Test
        @DisplayName("템플릿 폴백 문장은 통과 응답으로 기록하지 않는다")
        void fallbackNotRecordedAsAccepted() {
            renderOnce(scripted(MISMATCH, MISMATCH, MISMATCH), "case");

            assertThat(meter.acceptedLines()).isEmpty();
        }

        @Test
        @DisplayName("여러 렌더 누적 집계")
        void accumulatesAcrossRenders() {
            renderOnce(scripted(MATCH), "r1");
            renderOnce(scripted(MISMATCH, MATCH), "r2");
            renderOnce(scripted(MISMATCH, MISMATCH, MISMATCH), "r3");

            assertThat(meter.renders()).isEqualTo(3);
            assertThat(meter.totalCalls()).isEqualTo(6);
            assertThat(meter.passedAt(1)).isEqualTo(1);
            assertThat(meter.passedAt(2)).isEqualTo(1);
            assertThat(meter.fallbackVerify()).isEqualTo(1);
            assertThat(meter.rejectedCount()).isEqualTo(4);
        }
    }

    // ── 헬퍼 ──

    private FeedbackContext alertContext() {
        return contextBuilder()
                .feedbackType(FeedbackType.ALERT)
                .savingsImpactWon(-100_000)
                .build();
    }

    /** 테스트 빌더 — 기본값으로 유효한 POSITIVE 컨텍스트 생성. */
    @Nested
    @DisplayName("#144 이번 주 총지출·직전 4주 평균·비율·속도 표기")
    class WeeklyTotalTest {

        /** 36주차와 같은 모양: 이번 주 185,533원, 지난주 483,950원, 직전 4주 평균 320,000원, 이번 달 누적 56%(보통 45%, 빠름). */
        private FeedbackContextBuilder week36() {
            return contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .availableBudgetWon(1_000_000)
                    .weekTotalWon(185_533)
                    .prevWeekTotalWon(483_950)
                    .recent4WeekAvgWon(320_000)
                    .pacing(new com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult(
                            0.56,
                            0.45,
                            1.24,
                            null,
                            3,
                            com.planus.backend.domain.aifeedback.core.PacingComparator.PacingDisplay.MEDIAN,
                            null,
                            null));
        }

        private String userPromptOf(FeedbackContext ctx) {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString()))
                    .thenReturn("이번 주는 185,533원을 써서 최근 4주 평균보다 134,467원 적게 썼어요.");
            renderer.render(ctx);
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client, atLeastOnce()).complete(anyString(), captor.capture());
            return captor.getAllValues().getFirst();
        }

        @Test
        @DisplayName("분석 재료에 이번 주 지출 비율, 직전 4주 평균 대비, 이번 주와 이번 달 속도가 반대라는 주의를 넣는다")
        void prompt_hasWeekShareAverageAndDirectionNote() {
            String prompt = userPromptOf(week36().build());

            assertThat(prompt)
                    .contains("- 이번 주 총 변동지출: 185,533원 (지난주 483,950원 대비 -298,417원)")
                    .contains("- 이번 주 지출만은 이번 달 예산의 19%")
                    .contains("- 직전 4주 주당 평균(= 평소): 320,000원 → 이번 주는 평소보다 134,467원 적음")
                    .contains("지금까지 쓴 누적 비율. 이번 주에 쓴 비율이 아님")
                    .contains("- 주의: 이번 주는 평소(직전 4주 평균)보다 적게 썼지만 이번 달 전체로는 보통 이맘때보다 빠른 속도");
        }

        @Test
        @DisplayName("첫 문장에 이번 주 총지출이 없으면 거절 — 반올림 표현은 허용")
        void firstSentence_mustHaveWeekTotal() {
            FeedbackContext ctx = week36().build();

            assertThat(renderer.verifyFirstSentence("이번 주는 18만 5천 원을 써서 최근 4주 평균보다 13만 원 적게 썼어요. 기타가 컸어요.", ctx))
                    .isTrue();
            // 직전 4주 평균이 있으면 평균 대비도 첫 문장에 (리뷰 지적)
            assertThat(renderer.verifyFirstSentence("이번 주는 185,533원을 썼어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyFirstSentence(
                            "이번 주는 185,533원을 썼어요.",
                            week36().recent4WeekAvgWon(0).build()))
                    .isTrue();
            assertThat(renderer.verifyFirstSentence("이번 주는 185,533원으로 평소(32만 원)보다 적게 썼어요.", ctx))
                    .isTrue();
            // 금액이 이번 주 총지출을 가리키는지: '이번 주'가 없으면 거절
            assertThat(renderer.verifyFirstSentence("월말 초과는 185,533원으로 평균보다 13만 원 적어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyFirstSentence("기타에서 큰 결제가 있었어요. 이번 주는 185,533원을 썼어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyFirstSentence("이번 주는 지출이 많이 줄었어요.", ctx)).isFalse();
            // 이번 주 지출이 없으면 검사하지 않는다
            assertThat(renderer.verifyFirstSentence("기록이 없어요.", contextBuilder().build()))
                    .isTrue();
        }

        @Test
        @DisplayName("끝까지 첫 문장 총지출만 빠지면 코드로 만든 첫 문장을 앞에 붙인다")
        void retryExhausted_prependsWeekTotalSentence() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("기타에서 큰 결제 한 건이 가장 컸어요.");

            Rendered out = renderer.render(week36().build());

            assertThat(out.text()).isEqualTo("이번 주는 185,533원을 써서 최근 4주 평균보다 134,467원 적게 썼어요. 기타에서 큰 결제 한 건이 가장 컸어요.");
            verify(client, times(3)).complete(anyString(), anyString());
        }

        @Test
        @DisplayName("템플릿 폴백도 이번 주 총지출로 시작한다")
        void template_startsWithWeekTotal() {
            when(llmProvider.getIfAvailable()).thenReturn(null);

            assertThat(renderer.render(week36().build()).text())
                    .startsWith("이번 주는 185,533원을 써서 최근 4주 평균보다 134,467원 적게 썼어요.");
            assertThat(FeedbackRenderer.weekTotalSentence(
                            week36().recent4WeekAvgWon(0).build()))
                    .isEqualTo("이번 주는 185,533원을 썼어요.");
        }

        @Test
        @DisplayName("이번 주가 줄었는데 '이번 주'에 빠른 속도를 붙이면 거절 — 이번 달 범위를 밝히면 통과 (#140 규칙 B②)")
        void pace_mustMatchWeekDirection() {
            FeedbackContext ctx = week36().build();

            assertThat(renderer.verifyPace("이번 주는 평소보다 쓰는 속도가 빠른 편이에요.", ctx)).isFalse();
            assertThat(renderer.verifyPace("이번 주는 평소처럼 지냈어요.", ctx)).isFalse();
            assertThat(renderer.verifyPace("이번 주는 줄었지만 이번 달 전체로는 보통 이맘때보다 빨라요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyPace("이번 주는 평소보다 적게 써서 속도를 늦췄어요.", ctx)).isTrue();
            // 직전 4주 평균이 없으면 방향을 알 수 없어 검사하지 않는다
            assertThat(renderer.verifyPace(
                            "이번 주는 속도가 빨랐어요.", week36().recent4WeekAvgWon(0).build()))
                    .isTrue();
        }

        @Test
        @DisplayName("지난주 대비 금액에 '평소보다'를 붙이면 거절 (#140 규칙 C)")
        void usual_meansRecentFourWeeks() {
            FeedbackContext ctx = week36().build();

            assertThat(renderer.verifyUsual("이번 주는 평소보다 30만 원 덜 썼어요.", ctx)).isFalse(); // 298,417원은 지난주 대비
            assertThat(renderer.verifyUsual("이번 주는 평소보다 13만 원 덜 썼어요.", ctx)).isTrue(); // 134,467원은 4주 평균 대비
            assertThat(renderer.verifyUsual("이번 주는 지난주보다 30만 원 덜 썼어요.", ctx)).isTrue();
        }

        @Test
        @DisplayName("이번 달 속도를 말한 구절은 실제 속도와 같아야 한다 — 좋은 예의 '빠르게'를 느린 주에 옮겨 쓴 사례 (#144 재측정 J082)")
        void monthPace_mustMatchData() {
            // 이번 달 누적 41%, 보통 이맘때 84% → 느림
            FeedbackContext slow = contextBuilder()
                    .pacing(new com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult(
                            0.41,
                            0.84,
                            0.49,
                            null,
                            3,
                            com.planus.backend.domain.aifeedback.core.PacingComparator.PacingDisplay.MEDIAN,
                            null,
                            null))
                    .build();

            assertThat(renderer.verifyMonthPace("이번 주는 많이 썼지만, 이번 달 전체로는 보통 이맘때보다 빠르게 쓰고 있어요.", slow))
                    .isFalse();
            assertThat(renderer.verifyMonthPace("이번 주는 많이 썼지만, 이번 달 전체로는 보통 이맘때보다 느리게 쓰고 있어요.", slow))
                    .isTrue();
            assertThat(renderer.verifyMonthPace("이번 주는 빠르게 늘었어요.", slow)).isTrue(); // 이번 달 구절이 아님
            assertThat(renderer.verifyMonthPace("이번 달 전체로는 빠르게 쓰고 있어요.", week36().build()))
                    .isTrue();
        }

        @Test
        @DisplayName("'모두 지키면' 효과 금액은 액션 카테고리를 모두 말할 때만 — 3개 중 2개만 말하고 전체 효과를 붙인 사례 (#144 재측정 J023·J032)")
        void effectScope_requiresAllCategories() {
            FeedbackContext ctx = contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .savingsImpactWon(-322_996)
                    .actions(List.of(
                            new ActionSummary("교통", 21_426, null, 1.0),
                            new ActionSummary("의류신발", 52_734, null, 1.0),
                            new ActionSummary("오락문화", 11_192, null, 1.0)))
                    .build();

            assertThat(renderer.verifyEffectScope(
                            "의류신발은 5만 3천 원, 교통은 2만 1천 원까지만 쓰면 월말 초과를 32만 원에서 24만 원으로 낮출 수 있어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyEffectScope("의류신발·교통·오락문화를 지키면 월말 초과를 32만 원에서 24만 원으로 낮출 수 있어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyEffectScope("의류신발은 5만 3천 원까지만 써보세요.", ctx))
                    .isTrue(); // 효과 금액 없음
        }

        @Test
        @DisplayName("보정해도 3문장 — 원 응답이 3문장이면 첫 문장을 코드 문장으로 바꾼다 (리뷰 지적)")
        void correction_keepsThreeSentences() {
            String fixed =
                    FeedbackRenderer.withWeekTotalFirst(week36().build(), "이번 주는 덜 썼어요. 기타가 가장 컸어요. 남은 기간 기타를 줄여봐요.");

            assertThat(fixed).isEqualTo("이번 주는 185,533원을 써서 최근 4주 평균보다 134,467원 적게 썼어요. 기타가 가장 컸어요. 남은 기간 기타를 줄여봐요.");
        }

        @Test
        @DisplayName("'이번 달 예산'의 '이번 달'은 속도의 기간이 아니다 — 같은 문장의 속도 구절도 검사 (리뷰 지적)")
        void pace_monthBudgetIsNotMonthScope() {
            FeedbackContext ctx = week36().build();

            assertThat(renderer.verifyPace("이번 주는 이번 달 예산의 19%를 썼고, 평소보다 빠른 속도였어요.", ctx))
                    .isFalse();
            assertThat(renderer.verifyMonthPace("이번 주는 이번 달 예산의 19%를 썼고, 평소보다 빠른 속도였어요.", ctx))
                    .isTrue(); // 이번 달 속도 구절이 아니므로 이번 달 검사 대상 아님
        }

        @Test
        @DisplayName("'예산 안에 들어온다'는 액션을 다 지켜 초과가 없어질 때, 모든 액션을 말할 때만 (리뷰 지적)")
        void withinBudget_requiresAllActions() {
            FeedbackContext covered = contextBuilder()
                    .savingsImpactWon(-200_000)
                    .actions(List.of(
                            new ActionSummary("기타", 120_000, null, 1.0), new ActionSummary("식대", 80_000, null, 1.0)))
                    .build();
            FeedbackContext remaining = contextBuilder()
                    .savingsImpactWon(-300_000)
                    .actions(List.of(
                            new ActionSummary("기타", 120_000, null, 1.0), new ActionSummary("식대", 80_000, null, 1.0)))
                    .build();

            assertThat(renderer.verifyEffectScope("기타에서 120,000원만 줄이면 이번 달 예산 안에 들어와요.", covered))
                    .isFalse();
            assertThat(renderer.verifyEffectScope("기타와 식대를 지키면 이번 달 예산 안에 들어와요.", covered))
                    .isTrue();
            assertThat(renderer.verifyEffectScope("기타와 식대를 지키면 이번 달 예산 안에 들어와요.", remaining))
                    .isFalse();
        }

        @Test
        @DisplayName("효과 금액은 효과를 말한 문장 안에서만 판정 — 같은 금액의 다른 문장은 오탐하지 않는다 (리뷰 지적)")
        void effectScope_onlyEffectSentence() {
            // 전체 초과 300,000 − 액션 합 150,000 = 150,000 → 이번 주 총지출과 우연히 같음
            FeedbackContext ctx = contextBuilder()
                    .weekTotalWon(150_000)
                    .savingsImpactWon(-300_000)
                    .actions(List.of(
                            new ActionSummary("기타", 100_000, null, 1.0), new ActionSummary("식대", 50_000, null, 1.0)))
                    .build();

            assertThat(renderer.verifyEffectScope("이번 주는 150,000원을 썼어요. 기타를 줄여봐요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyEffectScope("기타는 줄이고, 식대는 그대로 두면 월말 초과를 15만 원으로 낮출 수 있어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyEffectScope("식대는 그대로. 기타를 줄이면 월말 초과를 15만 원으로 낮출 수 있어요.", ctx))
                    .isFalse();
        }

        @Test
        @DisplayName("'평소보다'가 수식하는 금액만 검사 — 이번 주 총지출이 지난주 차이와 같아도 오탐하지 않는다 (리뷰 지적)")
        void usual_onlyModifiedAmount() {
            // 이번 주 100,000 / 지난주 200,000(차이 100,000) / 직전 4주 평균 140,000(차이 40,000)
            FeedbackContext ctx = contextBuilder()
                    .weekTotalWon(100_000)
                    .prevWeekTotalWon(200_000)
                    .recent4WeekAvgWon(140_000)
                    .build();

            assertThat(renderer.verifyUsual("이번 주는 100,000원을 써서 평소보다 40,000원 적게 썼어요.", ctx))
                    .isTrue();
            assertThat(renderer.verifyUsual("이번 주는 평소보다 10만 원 적게 썼어요.", ctx)).isFalse();
        }

        @Test
        @DisplayName("템플릿 폴백도 절약 액션의 예상 지출과 상한을 보여 준다 (리뷰 지적)")
        void template_showsCap() {
            when(llmProvider.getIfAvailable()).thenReturn(null);
            FeedbackContext ctx = week36().savingsImpactWon(-505_523)
                    .actions(List.of(new ActionSummary("기타", 100_000, null, 1.0, 180_000)))
                    .build();

            assertThat(renderer.render(ctx).text()).contains("남은 기간 기타는 예상 18만원 중 8만원까지만 쓰면");
        }

        @Test
        @DisplayName("절약 액션이 있으면 세 번째 문장은 코드가 만든다 — LLM이 세 문장을 써도 앞 두 문장만 쓰고 뒤에 붙인다 (#146)")
        void actionSentence_isBuiltByCode() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString()))
                    .thenReturn(
                            "이번 주는 185,533원을 써서 최근 4주 평균보다 134,467원 적게 썼어요. 기타가 가장 컸어요. 기타는 줄이고 식대는 그대로 두면 4만 원으로 낮출 수 있어요.");
            FeedbackContext ctx = week36().savingsImpactWon(-300_000)
                    .remainingDaysInMonth(23)
                    .actions(List.of(
                            new ActionSummary("기타", 215_261, null, 1.0, 430_522),
                            new ActionSummary("식대", 28_550, null, 1.0, 309_350)))
                    .build();

            assertThat(renderer.render(ctx).text())
                    .isEqualTo("이번 주는 185,533원을 써서 최근 4주 평균보다 134,467원 적게 썼어요. 기타가 가장 컸어요."
                            + " 남은 23일 동안 기타는 21만 5천 원까지만, 식대는 28만 원까지만 쓰면 월말 초과가 30만 원에서 5만 6천 원으로 줄어요.");
        }

        @Test
        @DisplayName("코드 문장: 초과를 다 덮으면 예산 안, 상한을 모르면 줄일 금액, 천 원 단위 내림 (#146)")
        void actionSentence_formats() {
            FeedbackContext covered = contextBuilder()
                    .savingsImpactWon(-100_000)
                    .remainingDaysInMonth(0)
                    .actions(List.of(new ActionSummary("기타", 100_000, null, 1.0)))
                    .build();

            assertThat(FeedbackRenderer.actionSentence(covered)).isEqualTo("남은 기간 기타는 10만 원 덜 쓰면 이번 달 예산 안에 들어와요.");
            assertThat(FeedbackRenderer.koWon(215_999, false)).isEqualTo("21만 5천 원");
            assertThat(FeedbackRenderer.koWon(215_500, true)).isEqualTo("21만 6천 원");
            assertThat(FeedbackRenderer.koWon(900, false)).isEqualTo("900원");
        }

        @Test
        @DisplayName("'가장 컸다'가 가장 큰 한 건이 아닌 카테고리에 붙으면 거절 (#146)")
        void largest_onlyOnTopTransaction() {
            FeedbackContext ctx = week36().weekHighlights(List.of(
                            new FeedbackRenderer.TransactionHighlight(
                                    java.time.LocalDate.of(2026, 5, 3), "식대", 130_000, null, null),
                            new FeedbackRenderer.TransactionHighlight(
                                    java.time.LocalDate.of(2026, 5, 4), "기타", 50_000, null, null)))
                    .build();

            assertThat(renderer.verifyLargest("식대 한 건이 가장 컸어요.", ctx)).isTrue();
            assertThat(renderer.verifyLargest("기타에서 결제가 가장 컸어요.", ctx)).isFalse();
            assertThat(renderer.verifyLargest("식대가 가장 컸고, 기타도 늘었어요.", ctx)).isTrue();
            // 비교 대상이 앞에 나와도 '가장 컸다'의 대상이 가장 큰 한 건이면 거절하지 않는다
            assertThat(renderer.verifyLargest("기타보다 식대 한 건이 가장 컸어요.", ctx)).isTrue();
            assertThat(renderer.verifyLargest("식대보다 기타 결제가 가장 컸어요.", ctx)).isFalse();
        }

        @Test
        @DisplayName("가장 큰 한 건은 주목 거래 목록이 아니라 따로 받은 이번 주 최대 거래로 검증 (CodeRabbit)")
        void largest_usesSeparateWeekLargest() {
            // 주목 거래에는 기타 5만 원만 있고, 메모·감정이 없는 식대 20만 원은 목록에서 빠져 있다
            FeedbackContext base = week36().weekHighlights(List.of(new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 5, 4), "기타", 50_000, null, null)))
                    .build();
            // 따로 받지 않으면 주목 거래 중 가장 큰 건(기타)이 기준이라, 기타에 붙인 '가장 컸다'가 통과한다
            assertThat(renderer.verifyLargest("기타에서 결제가 가장 컸어요.", base)).isTrue();

            FeedbackContext ctx = withWeekLargest(
                    base,
                    new FeedbackRenderer.TransactionHighlight(
                            java.time.LocalDate.of(2026, 5, 3), "식대", 200_000, null, null));
            assertThat(renderer.verifyLargest("식대 한 건이 가장 컸어요.", ctx)).isTrue();
            assertThat(renderer.verifyLargest("기타에서 결제가 가장 컸어요.", ctx)).isFalse();
        }

        private static FeedbackContext withWeekLargest(FeedbackContext c, FeedbackRenderer.TransactionHighlight top) {
            return new FeedbackContext(
                    c.predictedMonthEndWon(),
                    c.availableBudgetWon(),
                    c.savingsImpactWon(),
                    c.burnRate(),
                    c.pacing(),
                    c.hasAnomaly(),
                    c.anomalyCategoryName(),
                    c.anomalyMagnitude(),
                    c.anomalyWeeklyAmountWon(),
                    c.anomalyConfidence(),
                    c.anomalyEmotion(),
                    c.additionalHighAnomalies(),
                    c.weekEmotion(),
                    c.weekTotalWon(),
                    c.prevWeekTotalWon(),
                    c.complianceRate(),
                    c.overspendCategories(),
                    c.actions(),
                    c.weekHighlights(),
                    c.feedbackType(),
                    c.bandWidth(),
                    c.overallConfidence(),
                    c.anomalyBasis(),
                    c.anomalyWeeklyCount(),
                    c.remainingDaysInMonth(),
                    c.recent4WeekAvgWon(),
                    top);
        }

        @Test
        @DisplayName("마크다운 제목과 단어 안에 섞인 영문·그리스 문자는 거절 (#140 J153·J189)")
        void format_rejectsHeadingAndGarbled() {
            assertThat(renderer.verifyFormat("# 이번 주 소비 피드백\n이번 주는 18만 원을 썼어요."))
                    .isFalse();
            assertThat(renderer.verifyFormat("다른 카테goπ리 절제를 해봐요.")).isFalse();
            assertThat(renderer.verifyFormat("다른 카테go리 절제를 해봐요.")).isFalse();
            assertThat(renderer.verifyFormat("FBS 출금과 GS25 결제가 많았어요.")).isTrue();
            assertThat(renderer.verifyFormat("기타 지출이 1위예요. #1 원인은 기타예요.")).isTrue();
        }

        /** #170 A 8주차 r3 — 검증을 모두 통과해 사용자 문구로 나간 응답. */
        private static final String LEAKED = "이번 주는 610,490원을 써서 평소보다 299,049원 많았어요. 남은 2일 동안은 충동 지출을 최대한 忍耐하고,"
                + " 다음 달엔 식대 예산을 조정해보는 게 좋을 것 같아요.\n\n---\n\n죄송해요, 한자가 들어갔네요. 다시 쓸게요.\n\n"
                + "이번 주는 610,490원을 써서 평소보다 299,049원 많았어요.";

        @Test
        @DisplayName("한자, 줄바꿈·구분선, 사과·다시 쓰기 혼잣말은 거절 (#175)")
        void format_rejectsCjkLineBreaksAndMetaTalk() {
            assertThat(renderer.verifyFormat(LEAKED)).isFalse();
            // 각각 따로
            assertThat(renderer.verifyFormat("남은 2일 동안은 충동 지출을 최대한 忍耐해봐요.")).isFalse();
            assertThat(renderer.verifyFormat("セール 때문에 산 옷이 컸어요.")).isFalse();
            assertThat(renderer.verifyFormat("이번 주는 18만 원을 썼어요.\n식대가 가장 컸어요.")).isFalse();
            assertThat(renderer.verifyFormat("죄송해요, 다시 정리하면 이번 주는 18만 원을 썼어요.")).isFalse();
            assertThat(renderer.verifyFormat("이번 주는 18만 원을 썼어요. 다시 쓸게요.")).isFalse();
            // 앞뒤 공백·줄바꿈은 형식 문제가 아니다
            assertThat(renderer.verifyFormat("\n이번 주는 18만 원을 썼어요.\n")).isTrue();
            // 정상 문장의 '다시'는 막지 않는다
            assertThat(renderer.verifyFormat("다음 달엔 식대 예산을 다시 세워보면 좋겠어요.")).isTrue();
        }

        @Test
        @DisplayName("월말 결산도 형식이 깨지면 다시 받는다 (#175)")
        void monthEnd_retriesOnBrokenFormat() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString()))
                    .thenReturn("이번 달은 지출을 忍耐하며 보냈어요.")
                    .thenReturn("이번 달 결산이에요.");

            FeedbackRenderer.Rendered r = renderer.renderMonthEnd(new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 3), 1_940_547, 1_000_000, -940_547, List.of(), List.of()));

            assertThat(r.text()).isEqualTo("이번 달 결산이에요.");
            verify(client, times(2)).complete(anyString(), anyString());
        }

        @Test
        @DisplayName("재시도 이유가 새 형식 규칙을 알려준다 (#175)")
        void format_retryHint() {
            assertThat(FeedbackRenderer.retryHint("출력 형식"))
                    .contains("줄바꿈")
                    .contains("한자")
                    .contains("다시 쓸게요");
        }
    }

    @Nested
    @DisplayName("충동·후회 — 초과의 큰 부분인 이번 주 한 건에만 말하고 줄이자고 한다 (#173)")
    class NegativeEmotion {

        /** #170 9주차 재료: 기타 초과의 큰 부분이 4월 4일 충동 81,921원. 식대의 큰 한 건은 필요. */
        private FeedbackContext week(boolean thisWeek, String emotion) {
            return contextBuilder()
                    .feedbackType(FeedbackType.ALERT)
                    .remainingDaysInMonth(25)
                    .overspendCategories(List.of(
                            new CategoryOverspend(
                                    "기타",
                                    240_353,
                                    196_806,
                                    null,
                                    6,
                                    java.util.Map.of(),
                                    0,
                                    81_921,
                                    "카카오페이",
                                    java.time.LocalDate.of(2026, 4, 4),
                                    thisWeek,
                                    emotion),
                            new CategoryOverspend(
                                    "식대",
                                    150_000,
                                    90_000,
                                    null,
                                    4,
                                    java.util.Map.of(),
                                    0,
                                    60_000,
                                    "기념일",
                                    java.time.LocalDate.of(2026, 4, 2),
                                    true,
                                    "NECESSARY")))
                    .build();
        }

        private final FeedbackContext target = week(true, "IMPULSE");

        @Test
        @DisplayName("큰 한 건 줄에 감정을 주고 앞으로 줄이자고 안내한다. 감정이 충동·후회가 아니면 기존대로 다음 달 계획")
        void prompt() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("기록을 잘 남기고 계세요.");
            renderer.render(target);
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client).complete(anyString(), captor.capture());

            assertThat(captor.getValue())
                    .contains("이번 달 큰 한 건: 카카오페이 81,921원 (4월 4일, 이번 주 지출에 포함됨) — 월말 예상 초과의 큰 부분이다.")
                    .contains("감정: 충동 — 이 거래를 날짜나 금액으로 밝히고")
                    .contains("이번 달 큰 한 건: 기념일 60,000원 (4월 2일, 이번 주 지출에 포함됨) — 월말 예상 초과의 큰 부분이다."
                            + " '큰 부분'은 이 한 건에만 쓰고, 이번 주 지출 합계나 다른 거래에 쓰지 말 것."
                            + " 시점을 말하려면 이 날짜를 그대로 쓰고 '이번 달 초' 같은 말로 바꾸지 말 것."
                            + " 이미 쓴 돈이므로 줄이라고 하지 말고 다음 달 계획");
        }

        @org.junit.jupiter.params.ParameterizedTest
        @DisplayName("대상 거래를 밝히고 줄이자고 하면 통과")
        @org.junit.jupiter.params.provider.ValueSource(
                strings = {
                    "기타에서 4월 4일 81,921원이 가장 컸는데, 충동으로 쓴 지출인 만큼 이런 소비는 다음엔 줄여가는 게 좋겠어요.",
                    // 거래는 앞 문장, 감정과 줄이자는 말은 다음 문장
                    "기타에서 FBS 출금 81,921원이 평소 기타 한 건 금액의 5.9배로 가장 컸고 기타 월말 초과의 큰 부분이에요. 충동으로 쓴 지출인 만큼 이런 소비는 다음엔 줄여가는 게 좋겠어요.",
                    // 그 카테고리 초과의 큰 부분이라는 말은 재료가 계산한 사실이라 원인으로 이어도 된다
                    "4월 4일 충동 구매한 81,921원이 기타 월말 초과의 큰 부분이라서, 이런 소비는 다음엔 줄여가는 게 좋겠어요.",
                    // 충동·후회를 말하지 않으면 검사 대상이 아니다
                    "이번 주는 300,206원을 써서 평소보다 124,398원 적게 썼어요."
                })
        void passes(String text) {
            assertThat(renderer.verifyNegativeEmotion(text, target)).isTrue();
        }

        @org.junit.jupiter.params.ParameterizedTest
        @DisplayName("감정만 짚고 끝나거나, 대상이 아닌 거래의 감정을 말하거나, 저축 목표 이탈의 원인으로 이으면 거절")
        @org.junit.jupiter.params.provider.ValueSource(
                strings = {
                    // #170 develop 9주차 r3 — 감정만 짚고 끝남
                    "기타에서 4월 4일에 쓴 81,921원 한 건이 평소 기타 한 건 금액의 5.9배로 가장 컸고 충동 지출이라 아쉬워요.",
                    // #173 1차 6주차 r3 — 초과 원인이 아닌 소액 후회 거래
                    "교통에서 택시 2건이 모두 후회 지출이었던 만큼 이런 소비는 줄여가는 게 좋겠어요.",
                    // 대상 아닌 거래를 금액까지 밝혀도 거절
                    "3월 23일 119,790원짜리 식대도 충동 지출이었으니 이런 소비는 줄여가는 게 좋겠어요.",
                    // #170 J077 — 저축 목표 이탈의 원인
                    "기타에서 81,921원 결제가 가장 컸고, 충동과 후회 소비가 섞여 있어서 이대로면 월말에 저축 목표에서 712,617원 멀어질 것 같아요. 이런 소비는 줄여가요."
                })
        void rejects(String text) {
            assertThat(renderer.verifyNegativeEmotion(text, target)).isFalse();
        }

        @org.junit.jupiter.params.ParameterizedTest
        @DisplayName("줄일 필요 없다, 다음 문장의 원인 연결, 비대상 거래의 감정, 금액을 줄이자는 말은 거절 (CodeRabbit)")
        @org.junit.jupiter.params.provider.ValueSource(
                strings = {
                    "4월 4일 충동으로 쓴 81,921원 같은 소비는 다음에 줄일 필요가 없어요.",
                    "4월 4일 충동으로 쓴 81,921원 같은 소비는 다음엔 줄여가는 게 좋겠어요. 이 때문에 저축 목표에서 멀어질 것 같아요.",
                    "기타에서 81,921원 결제가 컸고, 식대는 후회한 지출이라 이런 소비는 줄여가는 게 좋겠어요.",
                    "4월 4일 충동으로 쓴 81,921원 같은 소비는 다음에는 81,921원을 줄여봐요."
                })
        void rejectsReviewCases(String text) {
            assertThat(renderer.verifyNegativeEmotion(text, target)).isFalse();
        }

        @Test
        @DisplayName("큰 한 건이 지난주 거래이거나 충동·후회가 아니면 감정을 말할 대상이 없다")
        void noTarget() {
            String text = "기타에서 4월 4일 81,921원이 가장 컸는데, 충동으로 쓴 지출인 만큼 이런 소비는 다음엔 줄여가는 게 좋겠어요.";
            assertThat(renderer.verifyNegativeEmotion(text, week(false, "IMPULSE")))
                    .isFalse();
            assertThat(renderer.verifyNegativeEmotion(text, week(true, "SATISFIED")))
                    .isFalse();
            assertThat(renderer.verifyNegativeEmotion(text, week(true, "REGRET")))
                    .isTrue();
        }

        @Test
        @DisplayName("재시도 이유가 대상과 표현을 구체적으로 알려준다")
        void retryHint() {
            assertThat(FeedbackRenderer.retryHint("부정 감정"))
                    .contains("'이번 달 큰 한 건'에 감정이 적힌 경우에만")
                    .contains("금액 없이")
                    .contains("원인으로 잇지 말 것");
        }
    }

    @Nested
    @DisplayName("월말 결산 표현 — 초과액을 지출액처럼, 'X에서만', 비중·건수 어림 (#177)")
    class MonthEndWording {

        private static final java.time.YearMonth JUNE = java.time.YearMonth.of(2026, 6);

        /** #177 기준선 6월의 금액. 측정 데이터는 기타에 예산이 있었지만, 여기서는 운영처럼 평소 대비(예산 0원)로 둔다. 실제 지출·기준 금액은 가상. */
        private final FeedbackRenderer.MonthEndContext june = new FeedbackRenderer.MonthEndContext(
                JUNE,
                1_356_901,
                1_000_000,
                -356_901,
                List.of(new FeedbackRenderer.CategoryResult("기타", 420_629, true, 720_629, 300_000)),
                List.of(new FeedbackRenderer.CategoryResult("숙박여행", 89_800, false, 10_200, 100_000)));

        /** 행동 금액 검사용 — 예문의 'N월엔'(3·6·7·8월)과 겹치지 않는 결산 달. */
        private final FeedbackRenderer.MonthEndContext january = new FeedbackRenderer.MonthEndContext(
                java.time.YearMonth.of(2026, 1), 1_100_000, 1_000_000, -100_000, List.of(), List.of());

        /** #177 기준선 4월 재료: 초과 카테고리 4개. */
        private final FeedbackRenderer.MonthEndContext april = new FeedbackRenderer.MonthEndContext(
                java.time.YearMonth.of(2026, 4),
                1_345_715,
                1_000_000,
                -345_715,
                List.of(
                        new FeedbackRenderer.CategoryResult("식대", 329_056, false, 680_756, 351_700),
                        new FeedbackRenderer.CategoryResult("기타", 238_449),
                        new FeedbackRenderer.CategoryResult("오락문화", 52_000),
                        new FeedbackRenderer.CategoryResult("정보통신", 12_100)),
                List.of(new FeedbackRenderer.CategoryResult("보건", 163_200)));

        @Test
        @DisplayName("재료가 카테고리별 기준·실제 지출·차이를 함께 주고, 차이가 지출액이 아님을 밝힌다")
        void prompt_showsBaseSpentAndDiff() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("6월 결산이에요.");
            renderer.renderMonthEnd(june);
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client, atLeastOnce()).complete(anyString(), captor.capture());

            assertThat(captor.getAllValues().get(0))
                    .contains("'더 씀'은 기준보다 더 쓴 금액이지 그 카테고리 지출액이 아님")
                    .contains("- 기타: 평소(직전 3개월 월평균) 300,000원, 실제 지출 720,629원 → 평소보다 420,629원 더 씀")
                    .contains("- 숙박여행: 예산 100,000원, 실제 지출 10,200원 → 예산보다 89,800원 덜 씀");
            // 새로 준 실제 지출·기준 금액은 숫자 검증 허용값
            assertThat(renderer.verifyMonthEndNumbers("기타는 이번 달 720,629원을 써서 평소보다 420,629원 더 썼어요.", june))
                    .isTrue();
        }

        @org.junit.jupiter.params.ParameterizedTest
        @DisplayName("초과액을 그 카테고리에서 나간 돈처럼 쓰면 거절 — 기준선 판정기 X 문장")
        @org.junit.jupiter.params.provider.ValueSource(
                strings = {
                    "6월은 가용예산 100만 원에서 356,901원을 초과해 총 1,356,901원을 썼어요. 기타 항목에서 420,629원이 나간 게 가장 컸는데, 다음 달에는 내역을 메모해봐요.",
                    "기타 항목에서 420,629원이 나온 게 가장 크게 영향을 미쳤는데, 세부 내역을 꼭 메모해두는 게 좋을 것 같아요.",
                    "다음 달은 기타 항목을 먼저 살펴보는 게 좋을 것 같은데, 금액이 420,629원으로 가장 크니까 내역을 분류해보세요."
                })
        void rejectsOverAsSpent(String text) {
            assertThat(renderer.verifyMonthEndWording(text, june)).isFalse();
        }

        @org.junit.jupiter.params.ParameterizedTest
        @DisplayName("초과액을 기준과의 차이로 쓰거나 실제 지출을 쓰면 통과")
        @org.junit.jupiter.params.provider.ValueSource(
                strings = {
                    "6월은 가용예산 100만 원에서 356,901원을 초과해 총 1,356,901원을 썼어요. 기타는 평소보다 420,629원 더 썼어요.",
                    "기타가 평소보다 420,629원 더 나온 게 가장 컸어요.",
                    "기타에 이번 달 720,629원을 썼어요. 숙박여행을 89,800원 아낀 건 잘하셨어요."
                })
        void passes(String text) {
            assertThat(renderer.verifyMonthEndWording(text, june)).isTrue();
        }

        /** 전체 초과 619,441원 중 식대 초과 비중이 식대 금액에 따라 정해지는 5월 재료. */
        private FeedbackRenderer.MonthEndContext may(long foodOver) {
            return new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 5),
                    1_619_441,
                    1_000_000,
                    -619_441,
                    List.of(
                            new FeedbackRenderer.CategoryResult("식대", foodOver),
                            new FeedbackRenderer.CategoryResult("숙박여행", 147_110),
                            // 5월의 나머지 초과 카테고리 7개(217,513원)를 하나로 — 식대 251,818원이면 초과합 616,441원의 41%
                            new FeedbackRenderer.CategoryResult("기타", 217_513)),
                    List.of());
        }

        @Test
        @DisplayName("'절반'은 그 카테고리의 실제 비중(순초과 기준)과 맞아야 한다 — 41%를 '절반 가까이'(J024)는 거절, 46%·56%는 통과")
        void half() {
            String near = "초과분의 절반 가까이가 식대에서 나왔는데, 외식이 잦았던 것 같아요.";
            String over = "식대가 전체 초과분의 절반 이상을 차지했어요.";
            assertThat(renderer.verifyMonthEndWording(near, may(251_818))).isFalse(); // 41%
            assertThat(renderer.verifyMonthEndWording(near, may(285_000))).isTrue(); // 46%
            assertThat(renderer.verifyMonthEndWording(over, may(251_818))).isFalse();
            assertThat(renderer.verifyMonthEndWording(over, may(346_887))).isTrue(); // 56%
            // 어느 카테고리의 비중인지 없으면 거절
            assertThat(renderer.verifyMonthEndWording("초과분의 절반 가까이가 외식이었어요.", may(285_000)))
                    .isFalse();
        }

        @Test
        @DisplayName("아낀 금액이 우연히 다른 카테고리 초과액과 같아도 아낀 절이면 거절하지 않는다 — #177 기준선 J016")
        void savingClauseNotOver() {
            var july = new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 7),
                    1_509_045,
                    1_000_000,
                    -509_045,
                    List.of(
                            new FeedbackRenderer.CategoryResult("식대", 287_423),
                            new FeedbackRenderer.CategoryResult("정보통신", 30_000)),
                    List.of(new FeedbackRenderer.CategoryResult("식료품", 30_000)));
            assertThat(renderer.verifyMonthEndWording(
                            "식대가 무려 287,423원이나 넘어서 전체 초과분의 절반 이상을 차지했는데, 식료품은 오히려 3만 원 아꼈으니 그 흐름을 살려봐요.", july))
                    .isTrue();
        }

        @Test
        @DisplayName("#179 오탐 — 두 카테고리를 합친 '절반'은 합으로 비교하고, 금액 나열의 쉼표에서 절을 자르지 않는다")
        void combinedShareAndAmountList() {
            // #177 C 05 r1: 식대 41% + 숙박여행 24% = 64% — 맞는 문장
            String combined = "초과분 중 가장 큰 건 식대로 예산보다 251,818원 더 나갔고, 숙박여행도 147,110원 더 써서 두 항목만 합쳐도 전체 초과의 절반을 훌쩍 넘어요.";
            assertThat(renderer.verifyMonthEndWording(combined, may(251_818))).isTrue();
            // 합이 절반에 못 미치면 여전히 거절 (식대 16% + 숙박여행 24% = 40%)
            assertThat(renderer.verifyMonthEndWording(combined.replace("251,818", "100,000"), may(100_000)))
                    .isFalse();
            // #177 C 06 r3: "각각 54,000원, 32,485원씩 예산을 넘겼어요" — 쉼표 뒤 금액은 같은 절
            assertThat(renderer.verifyMonthEndWording("기타와 오락문화도 각각 238,449원, 52,000원씩 예산을 넘겼어요.", april))
                    .isTrue();
            // 쉼표 뒤가 금액이 아니면 여전히 절을 나눈다
            assertThat(renderer.verifyMonthEndWording("기타는 238,449원, 그래도 잘 버텼어요.", april))
                    .isFalse();
        }

        @Test
        @DisplayName("'더라고요'는 초과 표현이 아니고, 초과분이 아닌 '절반'과 다른 카테고리의 같은 금액은 거절하지 않는다 (CodeRabbit)")
        void reviewCases() {
            assertThat(renderer.verifyMonthEndWording("기타에서 420,629원이 나갔더라고요.", june))
                    .isFalse();
            assertThat(renderer.verifyMonthEndWording("이번 달 지출은 예산의 절반 수준이에요.", june))
                    .isTrue();
            var swapped = new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 6),
                    90_000,
                    90_000,
                    0,
                    List.of(new FeedbackRenderer.CategoryResult("식대", 30_000, false, 60_000, 30_000)),
                    List.of(new FeedbackRenderer.CategoryResult("식료품", 30_000, false, 30_000, 60_000)));
            assertThat(renderer.verifyMonthEndWording("식료품은 30,000원을 썼어요.", swapped))
                    .isTrue();
        }

        @Test
        @DisplayName("재료에 없는 상쇄 어림·건수는 거절, 'X에서만'은 프롬프트로만 막는다")
        void offsetCountAndOnly() {
            // J002
            assertThat(renderer.verifyMonthEndWording("식대에서 329,056원이 더 나오면서 절약분을 대부분 상쇄해버렸어요.", april))
                    .isFalse();
            // J014
            assertThat(renderer.verifyMonthEndWording("식대에서 329,056원이 한 번에 더 나간 게 초과의 주원인이에요.", april))
                    .isFalse();
            // J005 — 판정기도 O·X가 갈린 강조 표현이고, 검사하면 "그 안에서만 쓰는 방식" 같은 제안까지 거절된다
            assertThat(renderer.verifyMonthEndWording("식대에서만 329,056원이 더 나온 게 아쉬워요.", april))
                    .isTrue();
        }

        @Test
        @DisplayName("비중(순초과 기준)은 가장 큰 카테고리에만, 초과합 30% 이상은 퍼센트 없이 언급 표시 (#179)")
        void prompt_share() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString())).thenReturn("결산이에요.");
            renderer.renderMonthEnd(may(251_818));
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client, atLeastOnce()).complete(anyString(), captor.capture());

            assertThat(captor.getAllValues().get(0))
                    .contains("- 식대: 예산보다 251,818원 더 씀 (전체 초과의 41%) — 가장 큼, 다음 달 행동은 이 카테고리로\n")
                    // 초과합 616,441원의 35% — 언급 표시만, 퍼센트는 주지 않는다 (#179 D: '초과분의 N%'로 줄여 써 순초과의 N%로 읽혔다)
                    .contains("- 기타: 예산보다 217,513원 더 씀 — 본문에서 함께 언급\n")
                    .contains("- 숙박여행: 예산보다 147,110원 더 씀\n");

            // 순초과보다 크면 퍼센트 대신 말로
            LlmClient c2 = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(c2);
            when(c2.complete(anyString(), anyString())).thenReturn("결산이에요.");
            renderer.renderMonthEnd(june);
            var cap2 = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(c2, atLeastOnce()).complete(anyString(), cap2.capture());
            assertThat(cap2.getAllValues().get(0)).contains("평소보다 420,629원 더 씀 (이 카테고리 하나가 전체 초과보다 큼)");
        }

        @org.junit.jupiter.params.ParameterizedTest
        @DisplayName("다음 달 행동에 이번 달 금액을 다음 달 목표·한도로 쓰면 거절 — #179 D' 사람 판정 X 4건")
        @org.junit.jupiter.params.provider.ValueSource(
                strings = {
                    "3월엔 의류신발 구매 전에 이번 달 예산 45,600원을 먼저 확인하고 그 안에서 살 것만 고르는 걸 해보세요.",
                    "다음 달은 식대를 820,550원보다 줄이는 게 우선인데, 외식 횟수를 주 단위로 미리 정해두고 그 안에서만 쓰는 방식으로 시작해보세요.",
                    "6월에는 식대를 391,000원 안쪽으로 맞추는 걸 목표로, 외식 전에 이번 달 식대 잔액을 먼저 확인하는 습관을 들여보는 게 좋을 것 같아요.",
                    "7월에는 기타 항목에서 뭔가 샀을 때 바로 메모해두는 습관을 들여서, 월말에 758,029원이 어디서 나왔는지 카테고리를 나눠볼 수 있게 해보세요.",
                    "8월에는 외식 빈도를 줄이는 것부터 시작해보는 게 좋을 것 같아요 — 식대 예산인 35만 500원 안에서 한 주 단위로 쪼개서 관리하면 초과가 쌓이기 전에 잡기 쉬워요."
                })
        void rejectsNextMonthTargetAmount(String action) {
            assertThat(renderer.verifyMonthEndActionAmount("이번 달은 예산을 넘겼어요. " + action, january))
                    .isFalse();
        }

        @org.junit.jupiter.params.ParameterizedTest
        @DisplayName("이번 달 금액임을 밝히고 근거로 쓰거나 행동 앞에서 말하면 통과 — 사람 판정 O")
        @org.junit.jupiter.params.provider.ValueSource(
                strings = {
                    "3월에는 의류신발 구매 전에 이번 달 199,900원 쓴 걸 한번 떠올리고, 한 달에 살 아이템 수를 미리 정해두는 방식을 써보세요.",
                    "다음 달은 식대 예산을 현실적으로 다시 설정해 보는 게 좋을 것 같아요 — 현재 예산 388,400원인데 실제로 820,550원을 쓰고 있으니, 먼저 한 달치 식비 패턴을 살펴보세요.",
                    "7월엔 기타 항목에 쓴 758,029원이 무엇인지 세부 내역을 카테고리별로 나눠보고, 그 중 고정·변동 지출을 분리해서 관리해 보는 게 좋을 것 같아요.",
                    "다음 달은 기타 카테고리에서 나간 758,029원이 어떤 항목들로 구성됐는지 먼저 세분화해서 기록해 두세요.",
                    "식대가 예산보다 251,818원 더 나온 만큼, 6월엔 외식 횟수나 금액에 간단한 기준을 하나 잡아두는 게 좋을 것 같아요.",
                    "3월엔 옷을 사기 전에 장바구니에 하루 담아두세요."
                })
        void allowsThisMonthAmount(String action) {
            assertThat(renderer.verifyMonthEndActionAmount("이번 달은 예산을 넘겼어요. " + action, january))
                    .isTrue();
        }

        @Test
        @DisplayName("CodeRabbit 회귀 — 결산 달 'N월엔'은 행동 문장이 아님, 앞 문장의 다음 달 한도, 금액이 아닌 쉼표 뒤 숫자, 합산 대상, 정확히 45%")
        void reviewCases179() {
            // 6월 결산의 "6월엔"은 다음 달 표시가 아니다 → 마지막 문장이 행동 문장
            assertThat(renderer.verifyMonthEndCoverage(
                            "6월엔 총 1,356,901원을 썼어요. 기타는 평소보다 420,629원 더 썼어요. 기타 내역을 매주 메모해보세요.", june))
                    .isTrue();
            // 마지막이 아닌 다음 달 문장의 한도도 거절
            assertThat(renderer.verifyMonthEndActionAmount(
                            "식대와 기타가 예산을 넘겼어요. 다음 달엔 식대를 680,756원 이하로 써보세요. 다음 달엔 외식 횟수를 미리 정해보세요.", april))
                    .isFalse();
            // 쉼표 뒤가 금액이 아니면 절을 나눈다 — 뒤 절의 '보다'가 앞 절 금액을 면제하지 않는다
            assertThat(renderer.verifyMonthEndWording("기타에서 420,629원이 나갔고, 7월엔 기타 지출을 예산보다 줄여봐요.", june))
                    .isFalse();
            var mixed = new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 5),
                    2_000_000,
                    1_000_000,
                    -1_000_000,
                    List.of(
                            new FeedbackRenderer.CategoryResult("식대", 280_000),
                            new FeedbackRenderer.CategoryResult("보건", 100_000),
                            new FeedbackRenderer.CategoryResult("교통", 350_000)),
                    List.of());
            // 합치는 절이 두 카테고리를 말하면 그 둘만 더한다 (보건 10% + 교통 35% = 45%, 식대는 제외)
            String combined = "식대는 예산보다 280,000원 더 썼고, 보건과 교통 두 항목을 합쳐 전체 초과의 절반 가까이예요.";
            assertThat(renderer.verifyMonthEndWording(combined, mixed)).isTrue(); // 정확히 45%
            assertThat(renderer.verifyMonthEndWording(combined.replace("절반 가까이", "절반 이상"), mixed))
                    .isFalse();
        }

        @Test
        @DisplayName("결산 대상 — 초과합 30% 이상은 본문에서, 가장 큰 카테고리는 마지막 문장(다음 달 행동)에서 다룬다 (#179 블라인드 판정 2월 6건)")
        void coverage() {
            var feb = new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 2),
                    1_214_040,
                    1_000_000,
                    -214_040,
                    List.of(
                            new FeedbackRenderer.CategoryResult("의류신발", 154_300, false, 199_900, 45_600),
                            new FeedbackRenderer.CategoryResult("식대", 97_814, false, 449_514, 351_700),
                            new FeedbackRenderer.CategoryResult("기타", 78_631, false, 466_931, 388_300),
                            new FeedbackRenderer.CategoryResult("교통", 14_300, false, 32_300, 18_000)),
                    List.of());
            String head = "2월은 예산보다 214,040원 초과했어요. 의류신발이 예산보다 154,300원 더 나가 초과의 대부분이었어요. ";
            // 사람이 틀렸다고 본 형태: 행동이 기타로 감
            assertThat(renderer.verifyMonthEndCoverage(head + "3월엔 기타 항목 지출을 월초에 한번 훑어보세요. 🙂", feb))
                    .isFalse();
            assertThat(renderer.verifyMonthEndCoverage(head + "3월엔 옷을 사기 전에 장바구니에 하루 담아두세요. 🙂", feb))
                    .isTrue();
            // 행동 뒤에 칭찬을 붙여도 행동 문장('N월엔')을 본다 (#177 A 6월 — 사람 판정 O)
            assertThat(renderer.verifyMonthEndCoverage(
                            head + "3월엔 옷을 사기 전에 장바구니에 하루 담아두세요. 식대를 예산 안에서 쓴 건 잘하셨어요.", feb))
                    .isTrue();
            assertThat(renderer.verifyMonthEndCoverage(head + "3월엔 기타 지출을 메모해 보세요. 식대를 예산 안에서 쓴 건 잘하셨어요.", feb))
                    .isFalse();
            // 초과합 30% 이상(4월 식대 52%, 기타 38%)인 기타를 본문에서 빠뜨리면 거절
            var apr = new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 4),
                    1_345_715,
                    1_000_000,
                    -345_715,
                    List.of(
                            new FeedbackRenderer.CategoryResult("식대", 329_056),
                            new FeedbackRenderer.CategoryResult("기타", 238_449),
                            new FeedbackRenderer.CategoryResult("오락문화", 64_100)),
                    List.of());
            assertThat(renderer.verifyMonthEndCoverage("식대가 예산보다 329,056원 더 나갔어요. 5월엔 외식 횟수를 정해보세요.", apr))
                    .isFalse();
            assertThat(renderer.verifyMonthEndCoverage(
                            "식대와 기타가 예산보다 각각 329,056원, 238,449원 더 나갔어요. 5월엔 외식 횟수를 정해보세요.", apr))
                    .isTrue();
            // 카테고리를 부르는 말 — "장 볼 때"는 식료품 (#142 8월 r2 오탐)
            var aug = new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 8),
                    1_288_592,
                    1_245_000,
                    -43_592,
                    List.of(
                            new FeedbackRenderer.CategoryResult("식료품", 42_438),
                            new FeedbackRenderer.CategoryResult("교통", 31_323)),
                    List.of());
            assertThat(renderer.verifyMonthEndCoverage("식료품과 교통이 예산보다 더 나갔어요. 다음 달엔 장 볼 때 미리 목록 적어두고 그 품목만 사보세요.", aug))
                    .isTrue();
            // 다른 단어 안의 '장 볼'·'마트'는 식료품이 아니다 (CodeRabbit)
            assertThat(renderer.verifyMonthEndCoverage("식료품과 교통이 예산보다 더 나갔어요. 다음 달엔 통장 볼 때 교통비 내역을 정리해 보세요.", aug))
                    .isFalse();
            assertThat(renderer.verifyMonthEndCoverage("식료품과 교통이 예산보다 더 나갔어요. 다음 달엔 스마트폰으로 교통비를 기록해 보세요.", aug))
                    .isFalse();
            assertThat(renderer.verifyMonthEndCoverage("식료품과 교통이 예산보다 더 나갔어요. 다음 달엔 마트 가기 전에 목록을 적어 보세요.", aug))
                    .isTrue();
            // 초과 카테고리가 없으면 검사하지 않는다
            assertThat(renderer.verifyMonthEndCoverage(
                            "이번 달은 예산 안에서 썼어요.",
                            new FeedbackRenderer.MonthEndContext(
                                    java.time.YearMonth.of(2026, 4),
                                    900_000,
                                    1_000_000,
                                    100_000,
                                    List.of(),
                                    List.of())))
                    .isTrue();
        }

        @Test
        @DisplayName("거절되면 이유를 붙여 다시 받는다")
        void retriesWithHint() {
            LlmClient client = llmMock();
            when(llmProvider.getIfAvailable()).thenReturn(client);
            when(client.complete(anyString(), anyString()))
                    .thenReturn("기타 항목에서 420,629원이 나간 게 가장 컸어요.")
                    .thenReturn("기타는 평소보다 420,629원 더 썼어요.");

            FeedbackRenderer.Rendered r = renderer.renderMonthEnd(june);

            assertThat(r.text()).isEqualTo("기타는 평소보다 420,629원 더 썼어요.");
            var captor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(client, times(2)).complete(anyString(), captor.capture());
            assertThat(captor.getAllValues().get(1)).contains("[직전 답변이 거절된 이유: 결산 표현]");
        }
    }

    private static FeedbackContextBuilder contextBuilder() {
        return new FeedbackContextBuilder();
    }

    /** FeedbackContext는 record라 Builder가 없으므로 테스트용 빌더. */
    private static class FeedbackContextBuilder {
        private long predictedMonthEndWon = 800_000;
        private long availableBudgetWon = 1_000_000;
        private long savingsImpactWon = 200_000;
        private double burnRate = 0.8;
        private com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult pacing = null;
        private boolean hasAnomaly = false;
        private String anomalyCategoryName = null;
        private double anomalyMagnitude = 0;
        private long anomalyWeeklyAmountWon = 0;
        private Confidence anomalyConfidence = Confidence.LOW;
        private String anomalyEmotion = null;
        private List<FeedbackRenderer.AnomalyInfo> additionalHighAnomalies = List.of();
        private FeedbackRenderer.WeekEmotionSummary weekEmotion = null;
        private long weekTotalWon = 0L;
        private long prevWeekTotalWon = 0L;
        private double complianceRate = 0.0;
        private List<CategoryOverspend> overspendCategories = List.of();
        private List<ActionSummary> actions = List.of();
        private List<FeedbackRenderer.TransactionHighlight> weekHighlights = List.of();
        private FeedbackType feedbackType = FeedbackType.POSITIVE;
        private BandWidth bandWidth = null;
        private Confidence overallConfidence = Confidence.HIGH;
        private FeedbackRenderer.AnomalyBasis anomalyBasis = null;
        private int anomalyWeeklyCount = 0;
        private int remainingDaysInMonth = 0;
        private long recent4WeekAvgWon = 0L;

        FeedbackContextBuilder pacing(com.planus.backend.domain.aifeedback.core.PacingComparator.PacingResult v) {
            this.pacing = v;
            return this;
        }

        FeedbackContextBuilder remainingDaysInMonth(int v) {
            this.remainingDaysInMonth = v;
            return this;
        }

        FeedbackContextBuilder weekTotalWon(long v) {
            this.weekTotalWon = v;
            return this;
        }

        FeedbackContextBuilder prevWeekTotalWon(long v) {
            this.prevWeekTotalWon = v;
            return this;
        }

        FeedbackContextBuilder availableBudgetWon(long v) {
            this.availableBudgetWon = v;
            return this;
        }

        FeedbackContextBuilder recent4WeekAvgWon(long v) {
            this.recent4WeekAvgWon = v;
            return this;
        }

        FeedbackContextBuilder anomalyEmotion(String v) {
            this.anomalyEmotion = v;
            return this;
        }

        FeedbackContextBuilder weekEmotion(FeedbackRenderer.WeekEmotionSummary v) {
            this.weekEmotion = v;
            return this;
        }

        FeedbackContextBuilder anomalyWeeklyCount(int v) {
            this.anomalyWeeklyCount = v;
            return this;
        }

        FeedbackContextBuilder anomaly(
                String categoryName, double magnitude, long weeklyAmountWon, FeedbackRenderer.AnomalyBasis basis) {
            this.hasAnomaly = true;
            this.anomalyCategoryName = categoryName;
            this.anomalyMagnitude = magnitude;
            this.anomalyWeeklyAmountWon = weeklyAmountWon;
            this.anomalyConfidence = Confidence.HIGH;
            this.anomalyBasis = basis;
            return this;
        }

        FeedbackContextBuilder weekHighlights(List<FeedbackRenderer.TransactionHighlight> v) {
            this.weekHighlights = v;
            return this;
        }

        FeedbackContextBuilder overspendCategories(List<CategoryOverspend> v) {
            this.overspendCategories = v;
            return this;
        }

        FeedbackContextBuilder predictedMonthEndWon(long v) {
            this.predictedMonthEndWon = v;
            return this;
        }

        FeedbackContextBuilder savingsImpactWon(long v) {
            this.savingsImpactWon = v;
            return this;
        }

        FeedbackContextBuilder feedbackType(FeedbackType v) {
            this.feedbackType = v;
            return this;
        }

        FeedbackContextBuilder bandWidth(BandWidth v) {
            this.bandWidth = v;
            return this;
        }

        FeedbackContextBuilder actions(List<ActionSummary> v) {
            this.actions = v;
            return this;
        }

        FeedbackContextBuilder additionalHighAnomalies(List<FeedbackRenderer.AnomalyInfo> v) {
            this.additionalHighAnomalies = v;
            return this;
        }

        FeedbackContext build() {
            return new FeedbackContext(
                    predictedMonthEndWon,
                    availableBudgetWon,
                    savingsImpactWon,
                    burnRate,
                    pacing,
                    hasAnomaly,
                    anomalyCategoryName,
                    anomalyMagnitude,
                    anomalyWeeklyAmountWon,
                    anomalyConfidence,
                    anomalyEmotion,
                    additionalHighAnomalies,
                    weekEmotion,
                    weekTotalWon,
                    prevWeekTotalWon,
                    complianceRate,
                    overspendCategories,
                    actions,
                    weekHighlights,
                    feedbackType,
                    bandWidth,
                    overallConfidence,
                    anomalyBasis,
                    anomalyWeeklyCount,
                    remainingDaysInMonth,
                    recent4WeekAvgWon);
        }
    }

    @Nested
    @DisplayName("프롬프트 캐싱 지점 (#189)")
    class PromptCacheSplit {

        /** 나눠 받은 시스템 프롬프트를 기록하는 가짜 클라이언트. */
        private final List<String[]> calls = new java.util.ArrayList<>();

        private final LlmClient recording = new LlmClient() {
            @Override
            public String complete(String systemPrompt, String userPrompt) {
                throw new AssertionError("렌더러는 캐시 지점을 나눠 불러야 한다");
            }

            @Override
            public String complete(String stableSystem, String variableSystem, String userPrompt) {
                calls.add(new String[] {stableSystem, variableSystem});
                return "기록을 잘 남기고 계세요.";
            }
        };

        @Test
        @DisplayName("주간: 시점별 톤이 달라도 캐시되는 앞부분은 글자 하나 같고, 달라지는 지시는 뒷부분에만 있다")
        void weeklyStablePartIsIdenticalAcrossContexts() {
            when(llmProvider.getIfAvailable()).thenReturn(recording);
            for (BandWidth b : BandWidth.values()) {
                renderer.render(contextBuilder()
                        .feedbackType(FeedbackType.POSITIVE)
                        .bandWidth(b)
                        .build());
            }
            renderer.render(contextBuilder().feedbackType(FeedbackType.POSITIVE).build());

            assertThat(calls).hasSize(BandWidth.values().length + 1);
            assertThat(calls.stream().map(c -> c[0]).distinct()).hasSize(1);
            assertThat(calls.get(0)[0]).doesNotContain("월초이므로", "중간 시점이므로", "월말이라");
            assertThat(calls.stream().map(c -> c[1]))
                    .anySatisfy(v -> assertThat(v).contains("월초"))
                    .anySatisfy(v -> assertThat(v).contains("구체적이고 확신 있는"))
                    .anySatisfy(v -> assertThat(v).isEmpty());
        }

        @Test
        @DisplayName("월말: 시스템 프롬프트 전체가 캐시되는 앞부분이다")
        void monthEndCachesWholeSystem() {
            when(llmProvider.getIfAvailable()).thenReturn(recording);
            renderer.renderMonthEnd(new FeedbackRenderer.MonthEndContext(
                    java.time.YearMonth.of(2026, 1), 1_100_000, 1_000_000, -100_000, List.of(), List.of()));

            assertThat(calls).isNotEmpty().allSatisfy(c -> assertThat(c[1]).isEmpty());
            assertThat(calls.get(0)[0]).isNotBlank();
        }
    }
}
