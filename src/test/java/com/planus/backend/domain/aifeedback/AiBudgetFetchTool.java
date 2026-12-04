package com.planus.backend.domain.aifeedback;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.planus.backend.domain.aibudget.client.AiBudgetClient;
import com.planus.backend.domain.aibudget.client.dto.AiBudgetRequest;
import com.planus.backend.domain.aibudget.client.dto.AiBudgetResponse;
import com.planus.backend.domain.aibudget.config.AiBudgetProperties;
import com.planus.backend.domain.aifeedback.core.Categories;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 측정용 AI 예산을 운영과 같은 AI 예산 서버에서 받아 CSV로 고정한다 (#179, #142 첫 단계). 환경변수가 있을 때만 실행된다.
 *
 * <p>요청은 운영 {@code BudgetPlanService.buildRequest}와 같은 형식이다 — 프로필 7개 항목, 자기소개서, 직전 3개월의 월별·카테고리별 지출 합계(기타
 * 제외, 9개 카테고리). 지출은 {@code testdata/transactions.csv}에서 센다. 프로필은 개인정보라 저장소 밖 CSV({@code AI_BUDGET_USER_CSV},
 * 개발 DB {@code user_account} 내보내기 형식)에서 읽는다.
 *
 * <pre>
 * AI_BUDGET_FETCH_OUT=&lt;폴더&gt; AI_BUDGET_USER_CSV=&lt;user.csv&gt; AI_BUDGET_MONTHS=2026-08,2026-09,2026-10 AI_BUDGET_CALLS=2 \
 * RUNPOD_ENDPOINT=… RUNPOD_API_KEY=… PLANUS_TOKEN=… ./gradlew test --tests "*AiBudgetFetchTool*" -i
 * </pre>
 *
 * 출력: 호출마다 {@code <달>-<n>.json}, 달마다 첫 응답으로 만든 {@code budgets-ai.csv}({@code budgets.csv}와 같은 열, 기타 0원)와
 * {@code totals.csv}(달, 배분 합계, 저축, 운영 totalBudget).
 */
@EnabledIfEnvironmentVariable(named = "AI_BUDGET_FETCH_OUT", matches = ".+")
class AiBudgetFetchTool {

    private static final String[] AI_CATEGORIES = {"식료품", "의류신발", "보건", "교통", "오락문화", "교육", "식대", "숙박여행", "정보통신"};
    private static final String[] CSV_COLUMNS = {"식료품", "의류신발", "보건", "교통", "오락문화", "교육", "식대", "숙박여행", "정보통신", "기타"};

    @Test
    void fetch() throws Exception {
        Path out = Path.of(System.getenv("AI_BUDGET_FETCH_OUT"));
        Files.createDirectories(out);
        int calls = Integer.parseInt(Objects.requireNonNullElse(System.getenv("AI_BUDGET_CALLS"), "1"));
        List<YearMonth> months = new ArrayList<>();
        for (String m : System.getenv("AI_BUDGET_MONTHS").split(",")) months.add(YearMonth.parse(m.strip()));

        AiBudgetProperties props = new AiBudgetProperties();
        props.setBaseUrl(System.getenv("RUNPOD_ENDPOINT"));
        props.setApiKey(System.getenv("RUNPOD_API_KEY"));
        props.setPlanusToken(System.getenv("PLANUS_TOKEN"));
        AiBudgetClient client = new AiBudgetClient(props);

        Map<String, String> user = readUser(Path.of(System.getenv("AI_BUDGET_USER_CSV")));
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        Map<Integer, Map<YearMonth, Long>> spent = monthlyByCategory();

        StringBuilder csv = new StringBuilder("month," + String.join(",", CSV_COLUMNS) + "\n");
        StringBuilder totals = new StringBuilder("month,call,allocations,savings,total_budget,elapsed_ms\n");
        for (YearMonth ym : months) {
            AiBudgetRequest request = request(user, ym, spent);
            Files.writeString(out.resolve(ym + "-request.json"), mapper.writeValueAsString(request));
            for (int n = 1; n <= calls; n++) {
                long start = System.currentTimeMillis();
                AiBudgetResponse response = client.requestPlan(request);
                long elapsed = System.currentTimeMillis() - start;
                Files.writeString(out.resolve(ym + "-" + n + ".json"), mapper.writeValueAsString(response));
                long alloc = response.budget().allocations().stream()
                        .mapToLong(AiBudgetResponse.Budget.Allocation::amount)
                        .sum();
                totals.append(ym)
                        .append(',')
                        .append(n)
                        .append(',')
                        .append(alloc)
                        .append(',')
                        .append(response.budget().savings())
                        .append(',')
                        .append(alloc + response.budget().savings())
                        .append(',')
                        .append(elapsed)
                        .append('\n');
                if (n == 1) {
                    Map<String, Long> byName = new LinkedHashMap<>();
                    for (var a : response.budget().allocations()) byName.put(a.category(), a.amount());
                    csv.append(ym);
                    // 운영은 기타를 0원으로 초기화하고 AI 배분에서 뺀다 (BudgetPlanService)
                    for (String c : CSV_COLUMNS) csv.append(',').append(byName.getOrDefault(c, 0L));
                    csv.append('\n');
                }
                System.out.printf(
                        "%s 호출 %d: 배분 %,d원, 저축 %,d원, %,dms%n",
                        ym, n, alloc, response.budget().savings(), elapsed);
            }
        }
        Files.writeString(out.resolve("budgets-ai.csv"), csv.toString());
        Files.writeString(out.resolve("totals.csv"), totals.toString());
    }

    /** 운영 buildRequest와 같은 형식. 소비내역은 직전 3개월 중 지출이 있는 달만. */
    private static AiBudgetRequest request(
            Map<String, String> u, YearMonth ym, Map<Integer, Map<YearMonth, Long>> spent) throws Exception {
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put(
                "성별",
                switch (u.get("gender").toUpperCase()) {
                    case "MALE" -> 1;
                    case "FEMALE" -> 2;
                    default -> 0;
                });
        profile.put("나이", Integer.parseInt(u.get("age")));
        profile.put("취업여부", boolCode(u.get("employment_status")));
        profile.put("주택소유유무", boolCode(u.get("home_ownership")));
        profile.put("월소득", Long.parseLong(u.get("monthly_income")));
        profile.put("월고정지출", fixedTotal(u.get("monthly_fixed_expenses")));
        profile.put("월목표저축액", Long.parseLong(u.get("monthly_savings_goal")));

        List<Map<String, Object>> history = new ArrayList<>();
        for (YearMonth m = ym.minusMonths(3); m.isBefore(ym); m = m.plusMonths(1)) {
            final YearMonth month = m;
            boolean any = false;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("기준월", m.toString());
            for (String c : AI_CATEGORIES) {
                long v = spent.getOrDefault(Categories.id(c), Map.of()).getOrDefault(month, 0L);
                any |= v > 0;
                entry.put(c, v);
            }
            if (any) history.add(entry);
        }
        return new AiBudgetRequest(u.get("id"), profile, u.get("self_introduction"), history);
    }

    static long fixedTotal(String json) throws Exception {
        if (json == null || json.isBlank()) return 0;
        long sum = 0;
        for (var item : new ObjectMapper().readTree(json))
            sum += item.path("amount").asLong();
        return sum;
    }

    private static int boolCode(String v) {
        if (v == null || v.isBlank()) return 0;
        return v.equalsIgnoreCase("t") || v.equalsIgnoreCase("true") ? 1 : 2;
    }

    /** 카테고리 → 달 → 지출 합계. 운영 쿼리처럼 type=EXPENSE 전체(고정 지출 포함). */
    private static Map<Integer, Map<YearMonth, Long>> monthlyByCategory() throws Exception {
        Map<Integer, Map<YearMonth, Long>> out = new TreeMap<>();
        DateTimeFormatter f = DateTimeFormatter.ofPattern("yyyy.MM.dd");
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                Objects.requireNonNull(AiBudgetFetchTool.class.getResourceAsStream("/testdata/transactions.csv"))))) {
            br.readLine();
            String line;
            while ((line = br.readLine()) != null) {
                String[] cols = line.split(",", -1);
                if (cols.length < 3 || cols[1].isBlank()) continue;
                YearMonth ym = YearMonth.from(LocalDate.parse(cols[0].strip(), f));
                out.computeIfAbsent(Integer.parseInt(cols[2].strip()), k -> new TreeMap<>())
                        .merge(ym, Long.parseLong(cols[1].strip()), Long::sum);
            }
        }
        return out;
    }

    /** 개발 DB user_account 내보내기 CSV의 첫 행. 자기소개서·고정지출에 쉼표·따옴표가 있어 CSV 규칙대로 읽는다. */
    private static Map<String, String> readUser(Path csv) throws Exception {
        List<List<String>> rows = parseCsv(Files.readString(csv).replace("﻿", ""));
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < rows.get(0).size(); i++)
            m.put(rows.get(0).get(i), rows.get(1).get(i));
        return m;
    }

    static List<List<String>> parseCsv(String s) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < s.length() && s.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (ch == '"') quoted = false;
                else cell.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                cell.setLength(0);
                if (!(row.size() == 1 && row.get(0).isEmpty())) rows.add(row);
                row = new ArrayList<>();
            } else cell.append(ch);
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }
}
