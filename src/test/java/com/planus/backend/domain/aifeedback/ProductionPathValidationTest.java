package com.planus.backend.domain.aifeedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.planus.backend.domain.aifeedback.action.SavingsActionCalculator;
import com.planus.backend.domain.aifeedback.ai.ActionEnricher;
import com.planus.backend.domain.aifeedback.cause.CauseSignalAssembler;
import com.planus.backend.domain.aifeedback.config.AiFeedbackProperties;
import com.planus.backend.domain.aifeedback.core.ActivityGuard;
import com.planus.backend.domain.aifeedback.core.AnomalyDetector;
import com.planus.backend.domain.aifeedback.core.BudgetProjector;
import com.planus.backend.domain.aifeedback.core.FeedbackTypeResolver;
import com.planus.backend.domain.aifeedback.core.PacingComparator;
import com.planus.backend.domain.aifeedback.entity.AiFeedback;
import com.planus.backend.domain.aifeedback.entity.Budget;
import com.planus.backend.domain.aifeedback.entity.BudgetCategory;
import com.planus.backend.domain.aifeedback.entity.Expense;
import com.planus.backend.domain.aifeedback.entity.UserProfile;
import com.planus.backend.domain.aifeedback.llm.AnthropicLlmClient;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer;
import com.planus.backend.domain.aifeedback.llm.LlmClient;
import com.planus.backend.domain.aifeedback.llm.LlmRenderMeter;
import com.planus.backend.domain.aifeedback.profile.ProfileUpdater;
import com.planus.backend.domain.aifeedback.repository.AiFeedbackRepository;
import com.planus.backend.domain.aifeedback.repository.BudgetCategoryRepository;
import com.planus.backend.domain.aifeedback.repository.BudgetRepository;
import com.planus.backend.domain.aifeedback.repository.ExpenseRepository;
import com.planus.backend.domain.aifeedback.repository.MemoQuestionQueueRepository;
import com.planus.backend.domain.aifeedback.repository.MonthEndVerificationRepository;
import com.planus.backend.domain.aifeedback.repository.UserProfileRepository;
import com.planus.backend.domain.aifeedback.repository.UserReactionRepository;
import com.planus.backend.domain.aifeedback.service.AiFeedbackService;
import com.planus.backend.domain.user.entity.UserAccount;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 운영 경로 검증 (#111) — {@link AiFeedbackService}를 그대로 호출해 실제 LLM으로 측정한다.
 *
 * <p>{@link WalkForwardValidationTest}는 피드백 컨텍스트를 테스트 안에서 다시 구현해 운영과 정의가 달랐다 (초과액: 실제 vs 월말 예상, 이번 주
 * 금액·건수 집계 기준, 지출 속도 비교 누락, 전월 일평균 계산). 이 테스트는 리포지토리만 CSV 기반 메모리 저장소로 바꾸고 분석·렌더링은 운영 코드를
 * 그대로 실행한다. Spring AI 행동 강화({@link ActionEnricher})만 목 — 결과가 프롬프트에 들어가지 않는다.
 *
 * <p>주차를 순서대로 생성해 프로필·준수율이 운영처럼 누적된다. 반복(LLM_REPEAT)마다 저장소를 새로 만든다.
 *
 * <p>실행: {@code LLM_REPEAT=3 ./gradlew testLlm --tests "*ProductionPathValidationTest"} (LLM_WEEKS로 주차 제한 가능)
 */
@DisplayName("운영 경로 검증 — AiFeedbackService 실제 호출")
class ProductionPathValidationTest {

    private static final long USER_ID = 1L;
    /**
     * 프로필 금액. 기본은 가용예산 100만 원(소득 120만, 고정 0, 저축 20만). {@code LLM_PROFILE=소득,고정지출,저축목표}로 바꿀 수 있다 — AI 예산
     * 서버로 받은 예산({@code LLM_BUDGETS_FILE})은 그 서버에 보낸 프로필의 가용예산에 맞춰 배분되므로, 같은 프로필로 측정해야 앞뒤가 맞는다 (#179).
     */
    private static final long[] PROFILE = Optional.ofNullable(System.getenv("LLM_PROFILE"))
            .filter(v -> !v.isBlank())
            .map(v -> Arrays.stream(v.split(","))
                    .mapToLong(s -> Long.parseLong(s.trim()))
                    .toArray())
            .orElse(new long[] {1_200_000L, 0L, 200_000L});

    private static final long MONTHLY_INCOME = PROFILE[0];
    private static final long FIXED_EXPENSES = PROFILE[1];
    private static final long SAVINGS_GOAL = PROFILE[2];

    /** {@code budgets.csv}에 더하거나 덮어쓸 예산 파일(같은 열). AI 예산 서버로 받은 달을 넣는다 (#179, {@link AiBudgetFetchTool}). */
    private static final String BUDGETS_FILE = System.getenv("LLM_BUDGETS_FILE");

    /** 월말 결산을 만들 달 ({@code LLM_MONTHS=2026-08,2026-09}). 비우면 예산이 있는 모든 달. */
    private static final Set<YearMonth> LLM_MONTHS = Optional.ofNullable(System.getenv("LLM_MONTHS"))
            .filter(v -> !v.isBlank())
            .map(v -> Arrays.stream(v.split(","))
                    .map(String::trim)
                    .map(YearMonth::parse)
                    .collect(Collectors.toSet()))
            .orElse(Set.of());

    private static final int FIRST_WEEK = 17;
    private static final LocalDate DATA_START = LocalDate.of(2026, 2, 1);
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy.MM.dd");
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private static final int LLM_REPEAT = Math.max(
            1, Integer.parseInt(Optional.ofNullable(System.getenv("LLM_REPEAT")).orElse("1")));
    /**
     * 생성을 시작할 주차. 기본은 {@value #FIRST_WEEK}주차(#111~#144 측정 구간), {@code LLM_WEEKS}에 더 이른 주차가 있으면 거기서 시작한다 —
     * 측정·조정에 쓰지 않은 5~16주차를 평가용으로 쓰기 위해 (#143). 앞 주차를 건너뛰어도 저장소는 같은 거래 내역을 쓴다.
     */
    private static int firstWeek() {
        return LLM_WEEKS.isEmpty()
                ? FIRST_WEEK
                : Math.min(FIRST_WEEK, LLM_WEEKS.stream().min(Integer::compare).orElse(FIRST_WEEK));
    }

    private static final Set<Integer> LLM_WEEKS = Optional.ofNullable(System.getenv("LLM_WEEKS"))
            .filter(v -> !v.isBlank())
            .map(v -> Arrays.stream(v.split(","))
                    .map(String::trim)
                    .map(Integer::parseInt)
                    .collect(Collectors.toSet()))
            .orElse(Set.of());

    /**
     * 월말 결산만 생성한다 ({@code LLM_MONTH_END_ONLY=1}). 월말 결산은 거래·예산만 보고 주간 피드백 이력에 의존하지 않으므로 주간 생성을 건너뛰어도 같은
     * 입력이 된다 — 월말만 측정할 때 주간 호출 비용을 쓰지 않기 위해 (#177).
     */
    private static final boolean MONTH_END_ONLY = "1".equals(System.getenv("LLM_MONTH_END_ONLY"));

    @Test
    @Tag("llm")
    @DisplayName("주간·월말 피드백을 운영 서비스로 생성하고 숫자 후검증 집계")
    void productionPath_render() throws Exception {
        String apiKey = System.getenv("ANTHROPIC_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "ANTHROPIC_API_KEY 미설정 → 스킵");

        List<Expense> expenses = loadTransactions();
        Map<YearMonth, Map<Integer, Long>> realBudgets = loadBudgets();
        LocalDate dataEnd = expenses.stream()
                .map(Expense::getDate)
                .max(Comparator.naturalOrder())
                .orElseThrow();
        Map<YearMonth, Map<Integer, Long>> budgets = withDefaultBudgets(realBudgets, dataEnd);
        LocalDate firstMonday = expenses.stream()
                .map(Expense::getDate)
                .min(Comparator.naturalOrder())
                .orElseThrow()
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));

        AnthropicLlmClient raw = new AnthropicLlmClient();
        setField(raw, "apiKey", apiKey);
        setField(raw, "maxTokens", 600);
        LlmRenderMeter weekly = new LlmRenderMeter();
        LlmRenderMeter monthly = new LlmRenderMeter();
        Map<String, Integer> typeCounts = new TreeMap<>();
        Set<Integer> syntheticWeeks = new java.util.TreeSet<>();

        for (int rep = 1; rep <= LLM_REPEAT; rep++) {
            // 반복마다 새 저장소 — 프로필·피드백 이력이 1주차부터 다시 쌓인다
            Store store = new Store(expenses, budgets);
            LlmRenderMeter[] current = {weekly};
            LlmClient routed = (system, user) -> current[0].wrap(raw).complete(system, user);
            AiFeedbackService service = store.service(routed);

            for (int week = firstWeek(); !MONTH_END_ONLY; week++) {
                LocalDate weekEnd = firstMonday.plusWeeks(week).minusDays(1);
                if (weekEnd.isAfter(dataEnd)) break;
                if (!LLM_WEEKS.isEmpty() && !LLM_WEEKS.contains(week)) continue;
                current[0] = weekly;
                weekly.begin();
                Optional<AiFeedback> fb = service.generateWeekly(USER_ID, weekEnd);
                fb.ifPresent(f -> typeCounts.merge(f.getFeedbackType(), 1, Integer::sum));
                if (fb.isPresent() && weekly.hasCallsInCurrentRender()) {
                    weekly.end(fb.get().getFeedbackText(), "제" + week + "주차", rep);
                    if (!realBudgets.containsKey(YearMonth.from(weekEnd))) syntheticWeeks.add(week);
                }
            }
            if (!LLM_WEEKS.isEmpty() && !MONTH_END_ONLY) continue; // 월말 전용이면 주차 필터는 무시한다
            for (YearMonth ym : realBudgets.keySet()) {
                if (ym.atEndOfMonth().isAfter(dataEnd)) continue;
                if (!LLM_MONTHS.isEmpty() && !LLM_MONTHS.contains(ym)) continue;
                current[0] = monthly;
                monthly.begin();
                Optional<AiFeedback> fb = service.generateMonthEnd(USER_ID, ym);
                if (fb.isPresent() && monthly.hasCallsInCurrentRender()) {
                    monthly.end(fb.get().getFeedbackText(), ym + " 월말", rep);
                }
            }
        }

        System.out.printf("%n=== 운영 경로 — 주간 피드백 유형 분포 (반복 %d회 합계) ===%n%s%n", LLM_REPEAT, typeCounts);
        System.out.printf("임의 예산(예산 파일에 없는 달) 주차: %s%n", syntheticWeeks);
        weekly.print("[운영 경로] 주간 피드백 (반복 " + LLM_REPEAT + "회)");
        monthly.print("[운영 경로] 월말 결산 (반복 " + LLM_REPEAT + "회)");
        assertThat(MONTH_END_ONLY ? monthly.renders() : weekly.renders()).isGreaterThan(0);
    }

    @Test
    @Tag("llm")
    @DisplayName("주간 프롬프트 출력 (LLM 호출 없음) — 분석 로직 변경 전후 비교용")
    void productionPath_prompts() throws Exception {
        List<Expense> expenses = loadTransactions();
        LocalDate dataEnd = expenses.stream()
                .map(Expense::getDate)
                .max(Comparator.naturalOrder())
                .orElseThrow();
        Map<YearMonth, Map<Integer, Long>> budgets = withDefaultBudgets(loadBudgets(), dataEnd);
        LocalDate firstMonday = expenses.stream()
                .map(Expense::getDate)
                .min(Comparator.naturalOrder())
                .orElseThrow()
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        String[] last = {null};
        LlmClient fake = (system, user) -> {
            last[0] = user;
            return "이번 주 피드백이에요.";
        };
        AiFeedbackService service = new Store(expenses, budgets).service(fake);

        int printed = 0;
        for (int week = firstWeek(); ; week++) {
            LocalDate weekEnd = firstMonday.plusWeeks(week).minusDays(1);
            if (weekEnd.isAfter(dataEnd)) break;
            last[0] = null;
            service.generateWeekly(USER_ID, weekEnd);
            if (last[0] == null) continue;
            System.out.printf("%n[제%d주차] (%s)%n%s%n", week, weekEnd, last[0]);
            printed++;
        }
        assertThat(printed).isGreaterThan(0);
    }

    /**
     * 기준선 측정 (#141, LLM 없음): 월말 예상 초과가 가장 큰 카테고리가 절약 액션에 없는 주, 그중 만족 태그 70% 규칙 때문인 주를 센다.
     *
     * <p>실행: {@code SATISFIED_BASELINE=1 ./gradlew test --tests "*satisfiedExclusionBaseline" -i}
     * 5~16주차(조정에 쓰지 않은 구간)와 17주차~(기존 측정 구간)를 나눠 출력한다.
     */
    @Test
    @DisplayName("[기준선] 가장 큰 초과 카테고리가 만족 70% 규칙으로 절약 액션에서 빠진 주")
    void satisfiedExclusionBaseline() throws Exception {
        Assumptions.assumeTrue(System.getenv("SATISFIED_BASELINE") != null, "SATISFIED_BASELINE 미설정 → 스킵");

        List<Expense> expenses = loadTransactions();
        LocalDate dataEnd = expenses.stream()
                .map(Expense::getDate)
                .max(Comparator.naturalOrder())
                .orElseThrow();
        Map<YearMonth, Map<Integer, Long>> budgets = withDefaultBudgets(loadBudgets(), dataEnd);
        LocalDate firstMonday = expenses.stream()
                .map(Expense::getDate)
                .min(Comparator.naturalOrder())
                .orElseThrow()
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        Store store = new Store(expenses, budgets);
        AiFeedbackService service = store.service((system, user) -> "이번 주 피드백이에요.");
        ObjectMapper mapper = new ObjectMapper();
        Set<Long> essential =
                new HashSet<>(new AiFeedbackProperties().getCategory().getEssential());

        // [구간][지표] 0: 초과 있는 ALERT 주, 1: 액션 있는 주, 2: 최대 초과 카테고리가 액션에 없음, 3: 그중 만족 70% 규칙 해당
        int[][] counts = new int[2][4];
        List<String> examples = new ArrayList<>();
        for (int week = 5; ; week++) {
            LocalDate weekEnd = firstMonday.plusWeeks(week).minusDays(1);
            if (weekEnd.isAfter(dataEnd)) break;
            Optional<AiFeedback> fb = service.generateWeekly(USER_ID, weekEnd);
            if (fb.isEmpty() || fb.get().getPayload() == null) continue;
            com.fasterxml.jackson.databind.JsonNode payload =
                    mapper.readTree(fb.get().getPayload());
            if (!"ALERT".equals(payload.path("feedbackType").asText())) continue;
            // 필수 카테고리는 원래 제외이므로 비교에서 뺀다
            Map<Integer, Long> over = new java.util.TreeMap<>();
            payload.path("overspend").fields().forEachRemaining(e -> {
                int cat = Integer.parseInt(e.getKey());
                if (!essential.contains((long) cat)) over.put(cat, e.getValue().asLong());
            });
            if (over.isEmpty()) continue;
            int bucket = week < FIRST_WEEK ? 0 : 1;
            counts[bucket][0]++;
            Set<Integer> actionCats = new HashSet<>();
            payload.path("actions")
                    .forEach(a -> actionCats.add(a.path("categoryId").asInt()));
            if (!actionCats.isEmpty()) counts[bucket][1]++;
            else continue; // 전체 초과가 없어 액션 자체가 없는 주는 비교하지 않는다
            int top = over.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .orElseThrow()
                    .getKey();
            if (actionCats.contains(top)) continue;
            counts[bucket][2]++;
            YearMonth ym = YearMonth.from(weekEnd);
            Map<String, Long> emotion = expenses.stream()
                    .filter(e -> e.isVariable()
                            && e.getCategoryId() == top
                            && YearMonth.from(e.getDate()).equals(ym)
                            && !e.getDate().isAfter(weekEnd)
                            && e.getEmotion() != null
                            && !e.getEmotion().isBlank())
                    .collect(Collectors.groupingBy(Expense::getEmotion, Collectors.counting()));
            long tagged = emotion.values().stream().mapToLong(Long::longValue).sum();
            double satisfied = tagged == 0 ? 0 : emotion.getOrDefault("SATISFIED", 0L) / (double) tagged;
            if (satisfied >= 0.70) {
                counts[bucket][3]++;
                examples.add(String.format(
                        "제%d주차 최대 초과 카테고리 %d (+%,d원) 만족 %.0f%% (태그 %d건), 제안된 카테고리 %s",
                        week, top, over.get(top), satisfied * 100, tagged, actionCats));
            }
        }
        String[] names = {"5~16주차 (조정에 쓰지 않은 구간)", "17주차~ (기존 측정 구간)"};
        for (int b = 0; b < 2; b++) {
            System.out.printf(
                    "%n[%s] 초과 있는 ALERT 주 %d, 그중 절약 액션 있는 주 %d%n"
                            + "  최대 초과 카테고리가 액션에 없는 주: %d (%.1f%%)%n"
                            + "  그중 해당 카테고리 만족 비중 70%% 이상: %d (현재 정책에는 만족 제외 규칙이 없다 — 제거 전 코드로 돌렸을 때만 제외 원인)%n",
                    names[b],
                    counts[b][0],
                    counts[b][1],
                    counts[b][2],
                    counts[b][1] == 0 ? 0.0 : 100.0 * counts[b][2] / counts[b][1],
                    counts[b][3]);
        }
        examples.forEach(System.out::println);
    }

    /**
     * 절약 시뮬레이션 측정 (#127, LLM 없음). 환경변수 {@code SIM_MEASURE}가 있을 때만 실행한다.
     *
     * <ul>
     *   <li>재계산 일치: 일요일 기준 {@code computeActionsAsOf}가 그 주 피드백에 저장된 액션과 같은가 (같은 계산이어야 한다)
     *   <li>주 단위 저장의 어긋남: 일요일에 저장한 뒤 1·3·6일 지나(같은 달 안) 열었을 때 저장분과 카테고리·감축액이 얼마나 다른가
     *   <li>방법·실현 가능성: 코드가 방법을 만들 수 있는 비율, 등급 분포, 방법의 횟수×건당 금액이 감축액과 맞는 정도
     * </ul>
     */
    @Test
    @DisplayName("[측정] 절약 시뮬레이션 — 재계산 일치, 저장 뒤 지난 날수별 어긋남, 방법·실현 가능성 분포")
    void simulationMeasure() throws Exception {
        Assumptions.assumeTrue(System.getenv("SIM_MEASURE") != null, "SIM_MEASURE 미설정 → 스킵");

        List<Expense> expenses = loadTransactions();
        LocalDate dataEnd = expenses.stream()
                .map(Expense::getDate)
                .max(Comparator.naturalOrder())
                .orElseThrow();
        Map<YearMonth, Map<Integer, Long>> budgets = withDefaultBudgets(loadBudgets(), dataEnd);
        LocalDate firstMonday = expenses.stream()
                .map(Expense::getDate)
                .min(Comparator.naturalOrder())
                .orElseThrow()
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        AiFeedbackService service = new Store(expenses, budgets).service((system, user) -> "이번 주 피드백이에요.");
        ObjectMapper mapper = new ObjectMapper();

        int weeks = 0, parityOk = 0;
        // 저장(일요일) 뒤 d일 지나 열었을 때 [액션이 다른 주, 카테고리 구성이 다른 주, 비교한 주, 겹치는 카테고리 수, 감축액 차이 합]
        int[] laterDays = {1, 3, 6};
        long[][] later = new long[laterDays.length][5];
        int cards = 0, withMethod = 0, arithmeticClose = 0, arithmeticChecked = 0;
        Map<String, Integer> levels = new java.util.TreeMap<>();
        for (int week = 5; ; week++) {
            LocalDate weekEnd = firstMonday.plusWeeks(week).minusDays(1);
            if (weekEnd.isAfter(dataEnd)) break;
            Optional<AiFeedback> fb = service.generateWeekly(USER_ID, weekEnd);
            if (fb.isEmpty() || fb.get().getPayload() == null) continue;
            com.fasterxml.jackson.databind.JsonNode payload =
                    mapper.readTree(fb.get().getPayload());
            if (!"ALERT".equals(payload.path("feedbackType").asText())) continue;
            Map<Integer, Long> stored = new java.util.TreeMap<>();
            payload.path("actions")
                    .forEach(a -> stored.put(
                            a.path("categoryId").asInt(), a.path("reductionWon").asLong()));
            if (stored.isEmpty()) continue;
            weeks++;

            Map<Integer, Long> sunday = reductions(service.computeActionsAsOf(USER_ID, weekEnd));
            if (sunday.equals(stored)) parityOk++;

            for (int k = 0; k < laterDays.length; k++) {
                LocalDate opened = weekEnd.plusDays(laterDays[k]);
                // 같은 달 안이고 데이터가 있는 날만 비교한다 (달이 바뀌면 기준이 달라진다)
                if (opened.isAfter(dataEnd) || opened.getMonth() != weekEnd.getMonth()) continue;
                Map<Integer, Long> later1 = reductions(service.computeActionsAsOf(USER_ID, opened));
                later[k][2]++;
                if (!later1.equals(stored)) later[k][0]++;
                if (!later1.keySet().equals(stored.keySet())) later[k][1]++;
                for (var en : stored.entrySet()) {
                    if (later1.containsKey(en.getKey())) {
                        later[k][3]++;
                        later[k][4] += Math.abs(later1.get(en.getKey()) - en.getValue());
                    }
                }
            }

            // 방법·실현 가능성 (일요일 기준 저장 액션)
            for (var a : payload.path("actions")) {
                int cat = a.path("categoryId").asInt();
                long reduction = a.path("reductionWon").asLong();
                LocalDate monthStart = weekEnd.withDayOfMonth(1);
                List<Expense> all = expenses.stream()
                        .filter(e -> e.isExpense()
                                && e.isVariable()
                                && e.getCategoryId() == cat
                                && !e.getDate().isAfter(weekEnd)
                                && !e.getDate().isBefore(monthStart.minusMonths(3)))
                        .toList();
                List<Expense> now = all.stream()
                        .filter(e -> !e.getDate().isBefore(monthStart))
                        .toList();
                List<Expense> past = all.stream()
                        .filter(e -> e.getDate().isBefore(monthStart))
                        .toList();
                long mtd = now.stream().mapToLong(Expense::getAmount).sum();
                long prev = past.stream()
                        .filter(e -> YearMonth.from(e.getDate()).equals(YearMonth.from(monthStart.minusMonths(1))))
                        .mapToLong(Expense::getAmount)
                        .sum();
                YearMonth ym = YearMonth.from(weekEnd);
                double priorRate = prev > 0 ? (double) prev / ym.minusMonths(1).lengthOfMonth() : 0.0;
                long remaining = BudgetProjector.remainingCategoryExpected(
                        mtd, weekEnd.getDayOfMonth(), ym.lengthOfMonth(), priorRate, null, null);
                var plan = com.planus.backend.domain.savingssimulation.core.SavingsMethodAnalyzer.analyze(
                        new com.planus.backend.domain.savingssimulation.core.SavingsMethodAnalyzer.Input(
                                cat,
                                a.path("dominantFactor").asText(null),
                                reduction,
                                weekEnd,
                                now,
                                past,
                                remaining,
                                false));
                cards++;
                levels.merge(plan.level().name(), 1, Integer::sum);
                if (plan.method() != null) {
                    withMethod++;
                    if (plan.cutCount() > 0 && !now.isEmpty()) {
                        long avg = mtd / now.size();
                        arithmeticChecked++;
                        // 덜 쓸 횟수 × 건당 평균이 감축액과 같은 규모인가 (반올림·상한 때문에 ±50% 이내면 일치로 센다)
                        if (Math.abs(plan.cutCount() * avg - reduction) <= reduction * 0.5) arithmeticClose++;
                    }
                }
            }
        }

        System.out.printf("%n=== 절약 시뮬레이션 측정 (ALERT·액션 있는 %d주) ===%n", weeks);
        System.out.printf("일요일 기준 재계산 = 저장된 액션: %d/%d주%n", parityOk, weeks);
        for (int k = 0; k < laterDays.length; k++) {
            System.out.printf(
                    "저장(일요일) %d일 뒤에 열었다면: 액션이 다른 주 %d/%d, 카테고리 구성이 다른 주 %d/%d, 겹치는 카테고리 감축액 평균 차이 %,d원%n",
                    laterDays[k],
                    later[k][0],
                    later[k][2],
                    later[k][1],
                    later[k][2],
                    later[k][3] == 0 ? 0 : later[k][4] / later[k][3]);
        }
        System.out.printf("방법 생성: %d/%d 카드, 실현 가능성 등급 분포 %s%n", withMethod, cards, levels);
        System.out.printf("빈도 방식 방법의 (덜 쓸 횟수 × 건당 평균)이 감축액과 ±50%% 이내: %d/%d%n", arithmeticClose, arithmeticChecked);
        assertThat(weeks).isGreaterThan(0);
    }

    private static Map<Integer, Long> reductions(AiFeedbackService.SavingsActionsAsOf r) {
        Map<Integer, Long> m = new java.util.TreeMap<>();
        r.actions().forEach(a -> m.put(a.categoryId(), a.reductionWon()));
        return m;
    }

    /**
     * 월말 재료의 카테고리 합이 예산 대비 초과와 맞는다 (#179). 평소를 모르는 예산 0원 카테고리(3월 보건 341,900원)와 지출 0원으로 남긴 예산(6월
     * 70,100원)이 재료에서 빠져, 초과 카테고리만으로 전체 초과를 설명할 수 없었다. 평소 대비로 비교한 카테고리가 있는 달은 기준이 달라 합이 맞지 않으므로
     * 뺀다.
     */
    @Test
    @DisplayName("[월말 재료] 예산 기준 카테고리의 '더 씀' − '덜 씀' 합이 예산 대비 초과와 같다")
    void monthEndMaterial_reconciles() throws Exception {
        List<Expense> expenses = loadTransactions();
        LocalDate dataEnd = expenses.stream()
                .map(Expense::getDate)
                .max(Comparator.naturalOrder())
                .orElseThrow();
        Map<YearMonth, Map<Integer, Long>> real = loadBudgets();
        Map<YearMonth, String> prompts = new LinkedHashMap<>();
        YearMonth[] cur = {null};
        LlmClient fake = (system, user) -> {
            prompts.putIfAbsent(cur[0], user);
            return "결산이에요.";
        };
        AiFeedbackService service = new Store(expenses, withDefaultBudgets(real, dataEnd)).service(fake);
        java.util.regex.Pattern line =
                java.util.regex.Pattern.compile("- \\S+: 예산 [\\d,]+원, 실제 지출 [\\d,]+원 → 예산보다 ([\\d,]+)원 (더|덜) 씀");
        java.util.regex.Pattern total = java.util.regex.Pattern.compile("예산 대비 (초과|절약): ([\\d,]+)원");
        int checked = 0;
        for (YearMonth ym : real.keySet()) {
            if (ym.atEndOfMonth().isAfter(dataEnd)) continue;
            cur[0] = ym;
            service.generateMonthEnd(USER_ID, ym);
            String p = prompts.get(ym);
            if (p == null || p.contains("평소(직전 3개월 월평균)")) continue;
            long sum = 0;
            for (var m = line.matcher(p); m.find(); )
                sum += (m.group(2).equals("더") ? 1 : -1)
                        * Long.parseLong(m.group(1).replace(",", ""));
            var t = total.matcher(p);
            assertThat(t.find()).isTrue();
            long expected = (t.group(1).equals("초과") ? 1 : -1)
                    * Long.parseLong(t.group(2).replace(",", ""));
            assertThat(sum).as("%s 재료의 카테고리 합", ym).isEqualTo(expected);
            checked++;
        }
        assertThat(prompts.get(YearMonth.of(2026, 3))).contains("- 보건: 예산 0원, 실제 지출 341,900원 → 예산보다 341,900원 더 씀");
        assertThat(prompts.get(YearMonth.of(2026, 6))).contains("- 교통: 예산 28,000원, 실제 지출 0원 → 예산보다 28,000원 덜 씀");
        assertThat(checked).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("[스모크] 가짜 LLM으로 운영 경로 조립 확인 — 35주차 프롬프트에 운영 정의 데이터가 들어감")
    void productionPath_smoke() throws Exception {
        List<Expense> expenses = loadTransactions();
        LocalDate dataEnd = expenses.stream()
                .map(Expense::getDate)
                .max(Comparator.naturalOrder())
                .orElseThrow();
        Map<YearMonth, Map<Integer, Long>> budgets = withDefaultBudgets(loadBudgets(), dataEnd);
        LocalDate firstMonday = expenses.stream()
                .map(Expense::getDate)
                .min(Comparator.naturalOrder())
                .orElseThrow()
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        List<String> prompts = new ArrayList<>();
        LlmClient fake = (system, user) -> {
            prompts.add(user);
            return "이번 주 피드백이에요.";
        };
        AiFeedbackService service = new Store(expenses, budgets).service(fake);

        int generated = 0;
        for (int week = FIRST_WEEK; week <= 35; week++) {
            if (service.generateWeekly(USER_ID, firstMonday.plusWeeks(week).minusDays(1))
                    .isPresent()) generated++;
        }
        Optional<AiFeedback> monthEnd = service.generateMonthEnd(USER_ID, YearMonth.of(2026, 7));

        assertThat(generated).isEqualTo(35 - FIRST_WEEK + 1);
        assertThat(monthEnd).isPresent();
        String week35 = prompts.stream()
                .filter(p -> p.contains("롯데월드"))
                .reduce((a, b) -> b)
                .orElseThrow();
        assertThat(week35).contains("29,150원 × 4건").contains("거래처별:");
    }

    /** CSV 기반 메모리 저장소 + 운영 서비스 조립. */
    private static final class Store {
        private final List<Expense> expenses;
        private final Map<YearMonth, Map<Integer, Long>> budgets;
        private final List<AiFeedback> feedbacks = new ArrayList<>();
        private UserProfile profile;

        Store(List<Expense> expenses, Map<YearMonth, Map<Integer, Long>> budgets) {
            this.expenses = expenses;
            this.budgets = budgets;
        }

        AiFeedbackService service(LlmClient llm) {
            UserAccountRepository userRepo = mock(UserAccountRepository.class);
            when(userRepo.findById(USER_ID))
                    .thenReturn(Optional.of(UserAccount.builder()
                            .id(USER_ID)
                            .monthlyIncome(MONTHLY_INCOME)
                            .monthlyFixedExpenses(
                                    FIXED_EXPENSES > 0
                                            ? List.of(new com.planus.backend.domain.user.dto.FixedExpenseItem(
                                                    "고정지출", FIXED_EXPENSES))
                                            : List.of())
                            .monthlySavingsGoal(SAVINGS_GOAL)
                            .build()));

            ExpenseRepository expenseRepo = mock(ExpenseRepository.class);
            when(expenseRepo.findByUserIdAndExpenseDateBetween(eq(USER_ID), any(), any()))
                    .thenAnswer(inv -> between(inv.getArgument(1), inv.getArgument(2)));
            when(expenseRepo.sumVariableExpensesByPeriod(eq(USER_ID), any(), any()))
                    .thenAnswer(inv -> between(inv.getArgument(1), inv.getArgument(2)).stream()
                            .filter(Expense::isVariable)
                            .mapToLong(Expense::getAmount)
                            .sum());

            BudgetRepository budgetRepo = mock(BudgetRepository.class);
            when(budgetRepo.findByUserIdAndYearMonth(eq(USER_ID), any())).thenAnswer(inv -> {
                YearMonth ym = YearMonth.from((LocalDate) inv.getArgument(1));
                if (!budgets.containsKey(ym)) return Optional.empty();
                return Optional.of(Budget.builder()
                        .id((long) (ym.getYear() * 100 + ym.getMonthValue()))
                        .userId(USER_ID)
                        .yearMonth(ym.atDay(1))
                        .totalBudget(MONTHLY_INCOME - FIXED_EXPENSES - SAVINGS_GOAL)
                        .build());
            });
            when(budgetRepo.existsByUserIdAndYearMonth(eq(USER_ID), any()))
                    .thenAnswer(inv -> budgets.containsKey(YearMonth.from((LocalDate) inv.getArgument(1))));

            BudgetCategoryRepository budgetCatRepo = mock(BudgetCategoryRepository.class);
            when(budgetCatRepo.findByBudgetId(anyLong())).thenAnswer(inv -> {
                long id = inv.getArgument(0);
                YearMonth ym = YearMonth.of((int) (id / 100), (int) (id % 100));
                return budgets.getOrDefault(ym, Map.of()).entrySet().stream()
                        .map(e -> BudgetCategory.builder()
                                .budgetId(id)
                                .categoryId(e.getKey())
                                .amount(e.getValue())
                                .build())
                        .toList();
            });

            AiFeedbackRepository feedbackRepo = mock(AiFeedbackRepository.class);
            when(feedbackRepo.save(any(AiFeedback.class))).thenAnswer(inv -> {
                AiFeedback f = inv.getArgument(0);
                if (!feedbacks.contains(f)) feedbacks.add(f);
                return f;
            });
            when(feedbackRepo.findByUserIdAndPeriodTypeAndPeriodStartAndPeriodEnd(eq(USER_ID), any(), any(), any()))
                    .thenAnswer(inv -> feedbacks.stream()
                            .filter(f -> Objects.equals(f.getPeriodType(), inv.getArgument(1))
                                    && Objects.equals(f.getPeriodStart(), inv.getArgument(2))
                                    && Objects.equals(f.getPeriodEnd(), inv.getArgument(3)))
                            .findFirst());
            when(feedbackRepo.findByUserIdAndPeriodTypeOrderByPeriodStartDesc(eq(USER_ID), any()))
                    .thenAnswer(inv -> feedbacks.stream()
                            .filter(f -> Objects.equals(f.getPeriodType(), inv.getArgument(1)))
                            .sorted(Comparator.comparing(AiFeedback::getPeriodStart)
                                    .reversed())
                            .toList());

            UserProfileRepository profileRepo = mock(UserProfileRepository.class);
            when(profileRepo.findByUserId(USER_ID)).thenAnswer(inv -> Optional.ofNullable(profile));
            when(profileRepo.save(any(UserProfile.class))).thenAnswer(inv -> {
                profile = inv.getArgument(0);
                return profile;
            });

            UserReactionRepository reactionRepo = mock(UserReactionRepository.class);
            when(reactionRepo.findByUserId(USER_ID)).thenReturn(List.of());
            MemoQuestionQueueRepository memoQueueRepo = mock(MemoQuestionQueueRepository.class);
            when(memoQueueRepo.countPendingForWeek(anyLong(), any())).thenReturn(0L);
            when(memoQueueRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            MonthEndVerificationRepository monthEndRepo = mock(MonthEndVerificationRepository.class);
            when(monthEndRepo.findByUserIdAndYearMonth(anyLong(), any())).thenReturn(Optional.empty());
            when(monthEndRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

            TransactionTemplate tx = mock(TransactionTemplate.class);
            when(tx.execute(any())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                TransactionCallback<Object> callback = inv.getArgument(0);
                return callback.doInTransaction(null);
            });

            AiFeedbackProperties props = new AiFeedbackProperties(); // 기본값 = application-aifeedback.yml 값
            ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
            ObjectProvider<LlmClient> provider = new ObjectProvider<>() {
                public LlmClient getObject() {
                    return llm;
                }

                public LlmClient getObject(Object... args) {
                    return llm;
                }

                public LlmClient getIfAvailable() {
                    return llm;
                }

                public LlmClient getIfUnique() {
                    return llm;
                }
            };

            return new AiFeedbackService(
                    userRepo,
                    expenseRepo,
                    budgetRepo,
                    budgetCatRepo,
                    feedbackRepo,
                    monthEndRepo,
                    profileRepo,
                    reactionRepo,
                    memoQueueRepo,
                    new AnomalyDetector(props),
                    new BudgetProjector(),
                    new FeedbackRenderer(provider),
                    new ActivityGuard(props),
                    new PacingComparator(),
                    new FeedbackTypeResolver(),
                    new CauseSignalAssembler(objectMapper),
                    new SavingsActionCalculator(props),
                    mock(ActionEnricher.class),
                    new ProfileUpdater(objectMapper),
                    props,
                    objectMapper,
                    Clock.system(ZoneId.of("Asia/Seoul")),
                    tx,
                    mock(ApplicationEventPublisher.class));
        }

        private List<Expense> between(LocalDateTime from, LocalDateTime to) {
            return expenses.stream()
                    .filter(e -> !e.getExpenseDate().isBefore(from)
                            && !e.getExpenseDate().isAfter(to))
                    .toList();
        }
    }

    /**
     * 예산 파일에 없는 달(8~11월)은 10개 카테고리에 가용예산을 균등 배분한 임의 예산으로 채운다 — 운영 서비스는 예산이 없는 달에 피드백을 만들지
     * 않으므로 하네스와 같은 주차를 비교하려면 필요하다. (하네스 WalkForwardValidationTest는 가용예산 ÷ 11을 카테고리 1~11에 넣어, 없는 11번이
     * "기타"로 한 번 더 들어갔다 — 따라 하지 않음.)
     */
    private static Map<YearMonth, Map<Integer, Long>> withDefaultBudgets(
            Map<YearMonth, Map<Integer, Long>> real, LocalDate dataEnd) {
        Map<YearMonth, Map<Integer, Long>> filled = new LinkedHashMap<>(real);
        long each = (MONTHLY_INCOME - FIXED_EXPENSES - SAVINGS_GOAL) / 10;
        for (YearMonth ym = YearMonth.from(DATA_START); !ym.isAfter(YearMonth.from(dataEnd)); ym = ym.plusMonths(1)) {
            if (filled.containsKey(ym)) continue;
            Map<Integer, Long> m = new java.util.HashMap<>();
            for (int cat = 1; cat <= 10; cat++) m.put(cat, each);
            filled.put(ym, m);
        }
        return filled;
    }

    private static List<Expense> loadTransactions() throws Exception {
        List<Expense> result = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                ProductionPathValidationTest.class.getResourceAsStream("/testdata/transactions.csv"))))) {
            br.readLine();
            String line;
            long id = 1L;
            while ((line = br.readLine()) != null) {
                String[] cols = line.split(",", -1);
                if (cols.length < 2 || cols[1].isBlank()) continue;
                LocalDate date = LocalDate.parse(cols[0].trim(), DATE_FMT);
                if (date.isBefore(DATA_START)) continue;
                result.add(Expense.builder()
                        .id(id++)
                        .userId(USER_ID)
                        .categoryId(Integer.parseInt(cols[2].trim()))
                        .type("EXPENSE")
                        .amount(Long.parseLong(cols[1].trim()))
                        .expenseDate(date.atStartOfDay())
                        .memo(cols.length > 5 ? cols[5].trim() : "")
                        .emotion(cols[3].trim())
                        .recurring("TRUE".equalsIgnoreCase(cols[4].trim()))
                        .planned(false)
                        .build());
            }
        }
        return result;
    }

    private static Map<YearMonth, Map<Integer, Long>> loadBudgets() throws Exception {
        Map<YearMonth, Map<Integer, Long>> result = readBudgets(new InputStreamReader(Objects.requireNonNull(
                ProductionPathValidationTest.class.getResourceAsStream("/testdata/budgets.csv"))));
        if (BUDGETS_FILE != null && !BUDGETS_FILE.isBlank())
            result.putAll(readBudgets(java.nio.file.Files.newBufferedReader(java.nio.file.Path.of(BUDGETS_FILE))));
        return result;
    }

    private static Map<YearMonth, Map<Integer, Long>> readBudgets(java.io.Reader reader) throws Exception {
        Map<YearMonth, Map<Integer, Long>> result = new LinkedHashMap<>();
        try (BufferedReader br = new BufferedReader(reader)) {
            br.readLine();
            String line;
            while ((line = br.readLine()) != null) {
                String[] cols = line.split(",", -1);
                if (cols.length < 11 || cols[0].isBlank()) continue;
                Map<Integer, Long> budget = new java.util.HashMap<>();
                for (int catId = 1; catId <= 10; catId++) {
                    String val = cols[catId].trim();
                    budget.put(catId, val.isEmpty() ? 0L : Long.parseLong(val));
                }
                result.put(YearMonth.parse(cols[0].trim(), MONTH_FMT), budget);
            }
        }
        return result;
    }

    private static void setField(Object obj, String fieldName, Object value) throws Exception {
        var field = obj.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(obj, value);
    }
}
