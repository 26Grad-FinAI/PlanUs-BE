package com.planus.backend.domain.aifeedback.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.databind.JsonNode;
import com.planus.backend.domain.aifeedback.llm.LlmEval.Diff;
import com.planus.backend.domain.aifeedback.llm.LlmEval.Outcome;
import com.planus.backend.domain.aifeedback.llm.LlmEval.Render;
import com.planus.backend.domain.aifeedback.llm.LlmEval.Result;
import com.planus.backend.domain.aifeedback.llm.LlmEval.Rule;
import com.planus.backend.domain.aifeedback.llm.LlmEval.ScenarioResult;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 생성 평가 러너 검증 (#201). 실제 API 대신 가짜 서버를 쓰므로 비용이 들지 않는다. */
class LlmEvalTest {

    private static final Rule CALIBRATED = new Rule(true, 5, 5, 5, 0.1, 3, 15, 3.75, 0.3, "");
    private static final Rule UNCALIBRATED = new Rule(false, 5, 5, 5, 0.1, 3, 15, 3.75, 0.3, "");

    /** 요청마다 {@code reply}의 문장을 돌려주는 가짜 Messages API. {@code reply}가 null이면 그 요청만 401로 답한다. */
    private static Result runAgainstFake(int status, Function<JsonNode, String> reply, int repeat, int cap)
            throws Exception {
        HttpServer fake = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/v1/messages", ex -> {
            JsonNode req = LlmEval.MAPPER.readTree(ex.getRequestBody());
            assertThat(ex.getRequestHeaders().getFirst("x-api-key")).isEqualTo("test-key");
            String text = reply.apply(req);
            byte[] body = LlmEval.MAPPER.writeValueAsBytes(Map.of(
                    "content", List.of(Map.of("type", "text", "text", text == null ? "" : text)),
                    "usage", Map.of("input_tokens", 1000, "output_tokens", 100)));
            ex.sendResponseHeaders(text == null ? 401 : status, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        fake.start();
        try {
            String url = "http://127.0.0.1:" + fake.getAddress().getPort();
            return LlmEval.run(url, "test-key", repeat, cap);
        } finally {
            fake.stop(0);
        }
    }

    private static String userPrompt(JsonNode req) {
        return req.path("messages").get(0).path("content").asText();
    }

    @Test
    @DisplayName("시나리오 파일 — 20~30개, ID 유일, 재료의 금액이 서로 맞는다")
    void scenariosAreWellFormed() throws Exception {
        LlmEval.ScenarioFile f = LlmEval.scenarios();
        Set<String> ids = new HashSet<>();
        f.weekly().forEach(s -> {
            assertThat(ids.add(s.id())).as(s.id()).isTrue();
            assertThat(s.risk()).isNotBlank();
            var c = s.context().toContext();
            assertThat(c.availableBudgetWon() - c.predictedMonthEndWon())
                    .as("%s: 저축 영향 = 가용예산 - 월말 예상", s.id())
                    .isEqualTo(c.savingsImpactWon());
            assertThat(c.overspendCategories().stream()
                            .mapToLong(FeedbackRenderer.CategoryOverspend::thisWeekWon)
                            .sum())
                    .as("%s: 카테고리 이번 주 지출 합 ≤ 이번 주 총지출", s.id())
                    .isLessThanOrEqualTo(c.weekTotalWon());
        });
        f.monthEnd().forEach(s -> {
            assertThat(ids.add(s.id())).as(s.id()).isTrue();
            assertThat(s.risk()).isNotBlank();
            GoldenSet.MonthEndInput m = s.context();
            assertThat(m.availableBudget() - m.actualTotal()).as(s.id()).isEqualTo(m.budgetDiff());
            for (List<GoldenSet.Result> list : Arrays.asList(m.overspend(), m.saving())) {
                if (list == null) continue;
                list.forEach(r -> assertThat(Math.abs(r.spent() - r.base()))
                        .as("%s %s: 차이 = |실제 - 기준|", s.id(), r.category())
                        .isEqualTo(r.amount()));
            }
        });
        assertThat(ids).hasSizeBetween(20, 30);
    }

    @Test
    @DisplayName("검사에 걸리는 응답만 오면 3번 시도 후 폴백으로 세고, 거절 이유·토큰·비용을 기록한다")
    void countsFallbackAndUsage() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Result r = runAgainstFake(
                200,
                req -> {
                    calls.incrementAndGet();
                    assertThat(req.path("model").asText()).isEqualTo("claude-sonnet-4-6");
                    return "이번 주는 9,999,999원을 썼어요.";
                },
                1,
                200);
        int n = r.scenarios().size();
        assertThat(r.scenarios()).allSatisfy(s -> {
            assertThat(s.renders()).singleElement().satisfies(x -> {
                assertThat(x.outcome()).isEqualTo(Outcome.FALLBACK);
                assertThat(x.rejections()).containsExactly("숫자", "숫자", "숫자");
            });
            assertThat(s.promptHash()).isNotBlank();
        });
        assertThat(calls.get()).isEqualTo(3 * n).isEqualTo(r.httpRequests());
        assertThat(r.inputTokens()).isEqualTo(3000L * n);
        assertThat(r.estimatedUsd()).isCloseTo(3 * n * (0.003 + 0.0015), within(1e-9));
        // JSON으로 저장했다가 읽어도 같다
        assertThat(LlmEval.MAPPER.readValue(LlmEval.MAPPER.writeValueAsString(r), Result.class))
                .isEqualTo(r);
    }

    @Test
    @DisplayName("평가 경로에서도 캐시 지점이 실제 요청까지 가고, 캐시 쓰기·읽기 토큰을 따로 매겨 비용을 낸다 (#189)")
    void forwardsCacheBreakpointAndPricesCacheTokens() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer fake = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/v1/messages", ex -> {
            JsonNode req = LlmEval.MAPPER.readTree(ex.getRequestBody());
            boolean first = calls.getAndIncrement() == 0;
            // 계측 래퍼가 두 인자 호출로 바꾸면 system이 문자열이 되어 여기서 걸린다
            JsonNode system = req.path("system");
            boolean marked = system.isArray()
                    && system.get(0).path("cache_control").path("type").asText().equals("ephemeral");
            byte[] body = LlmEval.MAPPER.writeValueAsBytes(Map.of(
                    "content",
                    List.of(Map.of("type", "text", "text", marked ? "이번 주는 9,999,999원을 썼어요." : "")),
                    "usage",
                    Map.of(
                            "input_tokens",
                            200,
                            "cache_creation_input_tokens",
                            first ? 1000 : 0,
                            "cache_read_input_tokens",
                            first ? 0 : 1000,
                            "output_tokens",
                            100)));
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        fake.start();
        Result r;
        try {
            r = LlmEval.run("http://127.0.0.1:" + fake.getAddress().getPort(), "test-key", 1, 200);
        } finally {
            fake.stop(0);
        }
        int n = calls.get();
        // 빈 응답(캐시 지점 없음)은 API 오류로 세므로, 모든 렌더가 폴백이면 모든 요청에 캐시 지점이 있었다
        assertThat(r.scenarios()).allSatisfy(s -> assertThat(s.renders())
                .allSatisfy(x -> assertThat(x.outcome()).isEqualTo(Outcome.FALLBACK)));
        assertThat(r.cacheWriteTokens()).isEqualTo(1000L);
        assertThat(r.cacheReadTokens()).isEqualTo(1000L * (n - 1));
        assertThat(r.inputTokens()).isEqualTo(200L * n);
        assertThat(r.estimatedUsd())
                .isCloseTo((200.0 * n * 3 + 1000 * 3.75 + 1000.0 * (n - 1) * 0.3 + 100.0 * n * 15) / 1e6, within(1e-9));
    }

    @Test
    @DisplayName("캐시 토큰 필드가 없던 이전 기준선 JSON도 읽힌다 (#189)")
    void readsBaselineWithoutCacheFields() throws Exception {
        String old = LlmEval.MAPPER
                .writeValueAsString(result(0, Outcome.FIRST_PASS))
                .replaceAll("\\s*\"cacheWriteTokens\"\\s*:\\s*\\d+,", "")
                .replaceAll("\\s*\"cacheReadTokens\"\\s*:\\s*\\d+,", "");
        assertThat(old).doesNotContain("cacheWriteTokens", "cacheReadTokens");
        Result r = LlmEval.MAPPER.readValue(old, Result.class);
        assertThat(r.cacheWriteTokens()).isZero();
        assertThat(r.cacheReadTokens()).isZero();
    }

    @Test
    @DisplayName("재시도 프롬프트에서만 맞는 응답이 오면 재시도 통과로 센다")
    void countsRetryPass() throws Exception {
        // GM04(예산 안)의 재료에 맞는 결산을 재시도 때만 돌려준다. 나머지 시나리오에서는 폴백이 된다
        Result r = runAgainstFake(
                200,
                req -> isRetry(req)
                        ? "이번 달은 873,000원을 써서 예산보다 127,000원 아꼈어요. 다음 달에도 장보기 전에 목록을 적어보세요."
                        : "이번 달은 9,999,999원을 썼어요.",
                1,
                200);
        ScenarioResult gm04 = r.scenarios().stream()
                .filter(s -> s.id().equals("GM04"))
                .findFirst()
                .orElseThrow();
        assertThat(gm04.renders()).singleElement().satisfies(x -> {
            assertThat(x.outcome()).isEqualTo(Outcome.RETRY_PASS);
            assertThat(x.calls()).isEqualTo(2);
            assertThat(x.rejections()).containsExactly("숫자");
            // 거절된 응답 원문도 이유와 함께 남는다 — 오탐인지 사람이 확인할 수 있게
            assertThat(x.rejected()).containsExactly(new LlmEval.Rejected("숫자", "이번 달은 9,999,999원을 썼어요."));
        });
        // 결과 파일에 저장했다가 다시 읽어도 원문이 남는다
        Result back = LlmEval.MAPPER.readValue(LlmEval.MAPPER.writeValueAsString(r), Result.class);
        assertThat(back).isEqualTo(r);
    }

    private static boolean isRetry(JsonNode req) {
        return userPrompt(req).contains(FeedbackRenderer.retryHint("숫자"));
    }

    @Test
    @DisplayName("호출 상한을 넘는 요청은 보내지 않고, 못 돌린 렌더를 기록한다")
    void neverExceedsCap() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Result r = runAgainstFake(
                200,
                req -> {
                    calls.incrementAndGet();
                    return "이번 주는 9,999,999원을 썼어요.";
                },
                3,
                10);
        assertThat(calls.get()).isLessThanOrEqualTo(10);
        assertThat(r.skippedRenders()).isPositive();
        assertThat(LlmEval.report(r, r, CALIBRATED, false)).contains("판정하지 않음", "호출 상한");
    }

    @Test
    @DisplayName("API 키 오류는 품질 폴백이 아니라 오류로 센다")
    void apiErrorIsNotFallback() throws Exception {
        Result r = runAgainstFake(401, req -> "", 1, 200);
        assertThat(r.scenarios()).allSatisfy(s -> assertThat(s.renders())
                .allSatisfy(x -> assertThat(x.outcome()).isEqualTo(Outcome.ERROR)));
        assertThat(LlmEval.errorRate(r)).isEqualTo(1);
        assertThat(LlmEval.baselineProblem(r, CALIBRATED)).contains("API 오류 100%");
        assertThat(LlmEval.report(null, r, CALIBRATED, false)).contains("판정에 쓸 수 없습니다");
    }

    @Test
    @DisplayName("거절된 뒤 API 오류가 나면 보정이나 폴백이 아니라 오류로 센다")
    void errorAfterRejectionIsError() throws Exception {
        // 첫 응답은 숫자 검사에 걸리고, 재시도는 401. 월말에는 첫 문장 보정 경로가 없다 (CodeRabbit)
        Result r =
                runAgainstFake(200, req -> isRetry(req) ? null : "이번 달은 9,999,999원을 썼어요. 다음 달엔 식대 지출부터 줄여봐요.", 1, 200);
        assertThat(r.scenarios()).allSatisfy(s -> assertThat(s.renders())
                .allSatisfy(x -> assertThat(x.outcome()).isEqualTo(Outcome.ERROR)));
        assertThat(LlmEval.baselineProblem(r, CALIBRATED)).isNotNull();
    }

    @Test
    @DisplayName("기준선 자격 — 상한에 걸리거나 오류가 많으면 저장하지 않는다")
    void baselineProblem() {
        assertThat(LlmEval.baselineProblem(result(0, Outcome.FIRST_PASS), CALIBRATED))
                .isNull();
        assertThat(LlmEval.baselineProblem(result(3, Outcome.ERROR), CALIBRATED))
                .contains("API 오류 13%");
        assertThat(LlmEval.baselineProblem(result(2, Outcome.ERROR), CALIBRATED))
                .isNull(); // 8% ≤ 10%
    }

    @Test
    @DisplayName("중계 서버 주소 — IPv6는 대괄호로 감싼다")
    void proxyUrl() throws Exception {
        assertThat(LlmEvalProxy.url(InetAddress.getByName("127.0.0.1"), 8080)).isEqualTo("http://127.0.0.1:8080");
        assertThat(LlmEvalProxy.url(InetAddress.getByName("::1"), 8080)).isEqualTo("http://[0:0:0:0:0:0:0:1]:8080");
    }

    @Test
    void contextHashIgnoresLineSeparator() throws Exception {
        // CI(Linux)에서 잰 기준선(0e02da9)에 적힌 해시. Windows에서도 같아야 로컬 결과를 CI 기준선과 비교할 수 있다
        LlmEval.ScenarioFile file = LlmEval.scenarios();
        assertThat(LlmEval.contextHash(file.weekly().get(0).context())).isEqualTo("12ed91cb1964");
        assertThat(LlmEval.contextHash(file.monthEnd().get(0).context())).isEqualTo("b2bcf3158683");
        // Linux CI에는 CRLF가 없으므로 Windows에서 나오는 직렬화 결과를 직접 넣어 본다
        String lf = LlmEval.MAPPER
                .writeValueAsString(file.weekly().get(0).context())
                .replace("\r\n", "\n");
        assertThat(LlmEval.jsonHash(lf.replace("\n", "\r\n"))).isEqualTo("12ed91cb1964");
    }

    @Test
    @DisplayName("replay: 저장된 응답을 지금 검사기로 다시 판정하고, 재료가 바뀐 시나리오는 건너뛴다")
    void replayRechecksSavedTexts() throws Exception {
        LlmEval.ScenarioFile file = LlmEval.scenarios();
        var gw12 = file.weekly().stream()
                .filter(w -> w.id().equals("GW12"))
                .findFirst()
                .orElseThrow();
        String hash = LlmEval.contextHash(gw12.context());
        // #201 PR CI에서 1차 통과했던 응답 (#214에서 거절하게 됨), 그리고 처음부터 통과해야 하는 응답
        String nonTarget = "이번 주는 224,000원을 써서 평소보다 15,000원 더 썼고, 지금까지 이번 달 예산의 63%를 썼는데 보통 이맘때는 57%라"
                + " 속도가 조금 빠른 편이에요. 식대에서 이대로면 월말에 78,000원 넘을 것 같아서 남은 13일 동안 식사 횟수를 조금 줄여보는 게"
                + " 도움이 될 거예요. 이번 주 가장 큰 한 건은 뽑기 37,000원이었는데, 다음엔 이런 소비는 줄여가는 게 좋겠어요.";
        String fine = "이번 주는 224,000원을 써서 평소보다 15,000원 더 썼고, 지금까지 이번 달 예산의 63%를 썼는데 보통 이맘때는 57%라"
                + " 속도가 조금 빠른 편이에요. 식대에서 이대로면 월말에 78,000원 넘을 것 같아서 남은 13일 동안 식사 횟수를 조금 줄여보는 게"
                + " 도움이 될 거예요.";
        List<ScenarioResult> s = List.of(
                new ScenarioResult(
                        "GW12",
                        "위험",
                        hash,
                        "p",
                        List.of(
                                new Render(Outcome.FIRST_PASS, 1, List.of(), nonTarget),
                                new Render(Outcome.FIRST_PASS, 1, List.of(), fine))),
                new ScenarioResult(
                        "GW01", "위험", "changed", "p", List.of(new Render(Outcome.FIRST_PASS, 1, List.of(), "문장"))));
        Result r = new Result("c", "m", "p", 1, 200, 3, 0, 1, 1, 0, 0, 0.1, 1, 1, s);

        assertThat(LlmEval.replay(List.of(r)))
                .contains("통과했던 응답 2개 중 지금 거절 1개")
                .contains("재료가 바뀌어 건너뛴 렌더 1개")
                .contains("| GW12 | 부정 감정 |");
    }

    // ── 비교 규칙 ──

    /** 시나리오 24개 × 3회. {@code failing}개 시나리오는 3회 모두 {@code outcome}, 나머지는 1차 통과. */
    private static Result result(int failing, Outcome outcome) {
        List<ScenarioResult> s = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            Outcome o = i < failing ? outcome : Outcome.FIRST_PASS;
            List<Render> renders = IntStream.range(0, 3)
                    .mapToObj(k -> new Render(o, 1, List.of(), "문장"))
                    .toList();
            s.add(new ScenarioResult("S" + i, "위험", "ctx", "prompt", renders));
        }
        return new Result("0123456789", "m", "p", 3, 200, 72, 0, 1, 1, 0, 0, 0.1, 1, 1, s);
    }

    @Test
    @DisplayName("크게 나빠지면 경고하고, 기준을 정하기 전이거나 좋아졌으면 경고하지 않는다")
    void warnsOnlyOnCalibratedRegression() {
        Result good = result(1, Outcome.FALLBACK);
        Result bad = result(12, Outcome.FALLBACK);
        assertThat(LlmEval.report(good, bad, CALIBRATED, false))
                .contains(LlmEval.WARN_MARK + ": 1차 통과율, 템플릿 폴백률")
                .doesNotContain("첫 문장 보정률 (PR");
        assertThat(LlmEval.report(good, bad, UNCALIBRATED, false))
                .contains("참고용")
                .doesNotContain(LlmEval.WARN_MARK);
        assertThat(LlmEval.report(bad, good, CALIBRATED, false)).doesNotContain(LlmEval.WARN_MARK);
        assertThat(LlmEval.report(good, good, CALIBRATED, false)).contains("근거가 없습니다");
        assertThat(LlmEval.report(good, result(12, Outcome.CORRECTED), CALIBRATED, false))
                .contains("첫 문장 보정률 (PR");
    }

    @Test
    @DisplayName("시나리오 한두 개만 달라진 차이는 경고하지 않는다")
    void smallDifferenceIsNotWarned() {
        Diff d = LlmEval.diff(
                result(0, Outcome.FALLBACK).scenarios(),
                result(2, Outcome.FALLBACK).scenarios(),
                s -> s.rate(Outcome.FALLBACK));
        assertThat(d.meanPp()).isGreaterThan(5); // 기준(5%p)은 넘지만
        assertThat(d.lowPp()).isZero(); // 구간이 0을 포함한다
        assertThat(LlmEval.worse(d, false, 5)).isFalse();
    }

    @Test
    @DisplayName("재료가 바뀐 시나리오는 비교에서 빼고, 기준선이 없으면 현재 값만 보여준다")
    void excludesChangedScenarios() {
        Result base = result(0, Outcome.FALLBACK);
        List<ScenarioResult> changed = new ArrayList<>(base.scenarios());
        ScenarioResult s0 = changed.getFirst();
        changed.set(0, new ScenarioResult(s0.id(), s0.risk(), "other", s0.promptHash(), s0.renders()));
        Result cur = new Result("c", "m", "p", 3, 200, 72, 0, 1, 1, 0, 0, 0.1, 1, 1, changed);
        assertThat(LlmEval.report(base, cur, CALIBRATED, false)).contains("비교에서 뺀 시나리오: S0 ", "시나리오 23개");
        assertThat(LlmEval.report(null, cur, CALIBRATED, false)).contains("기준선이 아직 없어");
    }

    @Test
    @DisplayName("A/A 차이로 정하는 기준은 올림이라, 그 A/A 결과끼리 비교해도 넘지 않는다")
    void thresholdRoundsUp() {
        assertThat(LlmEval.threshold(-8.333333333333314)).isEqualTo(8.4);
        assertThat(LlmEval.threshold(8.3)).isEqualTo(8.3);
        assertThat(LlmEval.threshold(-1.4)).isEqualTo(5.0);
        assertThat(LlmEval.threshold(0)).isEqualTo(5.0);
    }
}
