package com.planus.backend.domain.aifeedback.service;

import com.planus.backend.TestcontainersConfig;
import com.planus.backend.domain.aifeedback.action.ActionPlan;
import com.planus.backend.domain.aifeedback.ai.ActionEnricher;
import com.planus.backend.domain.aifeedback.ai.EnrichedAction;
import com.planus.backend.domain.aifeedback.ai.SavingsAnalysisTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * 절약 카드의 LLM 문구(현재 행동·목표 행동·인사이트)가 데이터와 맞는지 잰다 (#127). API 호출이 든다(Anthropic, 날짜당 1회).
 * 환경변수: SIM_LLM_DIR(CSV 폴더), SIM_LLM_DATES(호출할 날짜 수, 기본 10), ANTHROPIC_API_KEY. 거래 내용은 출력하지 않고,
 * 문구 원문은 폴더의 llm_out.tsv에만 쓴다(저장소 밖).
 */
@SpringBootTest(
        properties = {
            "spring.ai.anthropic.api-key=${ANTHROPIC_API_KEY:unset}",
            // 기본 모델 claude-sonnet-4-5는 2026-11-30에 종료돼 404가 난다
            "spring.ai.anthropic.chat.options.model=${SIM_LLM_MODEL:claude-sonnet-5-5}"
        })
@Import(TestcontainersConfig.class)
@ActiveProfiles("test")
class SimulationLlmTextMeasureTest {

    private static final Pattern COUNT = Pattern.compile("(\\d[\\d,]*)\\s*(?:번|회|건)");
    private static final Pattern WON_MAN = Pattern.compile("(\\d[\\d,]*(?:\\.\\d+)?)\\s*만\\s*원?");
    private static final Pattern WON = Pattern.compile("(\\d[\\d,]*)\\s*원");

    @Autowired
    private DataSource dataSource;

    @Autowired
    private AiFeedbackService service;

    @Autowired
    private ActionEnricher enricher;

    @Autowired
    private SavingsAnalysisTools tools;

    @Test
    @DisplayName("[측정·API] 절약 카드 LLM 문구 정확도 — 현재 행동의 횟수·금액이 도구 값과 맞는가")
    void llmTextAccuracy() throws Exception {
        String dir = System.getenv("SIM_LLM_DIR");
        Assumptions.assumeTrue(dir != null && System.getenv("ANTHROPIC_API_KEY") != null, "SIM_LLM_DIR·키 미설정 → 스킵");
        int maxDates = Integer.parseInt(System.getenv().getOrDefault("SIM_LLM_DATES", "10"));
        SimulationMeasureData.load(dataSource, Path.of(dir));
        long user = SimulationMeasureData.USER_ID;

        // 액션이 나오는 일요일을 고르게 뽑는다 (월·주 위치가 섞이도록)
        List<LocalDate> sundays = new ArrayList<>();
        for (LocalDate d = LocalDate.of(2026, 4, 5); !d.isAfter(LocalDate.of(2026, 11, 22)); d = d.plusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SUNDAY
                    && !service.computeActionsAsOf(user, d).actions().isEmpty()) sundays.add(d);
        }
        List<LocalDate> dates = new ArrayList<>();
        for (int i = 0; i < maxDates && i < sundays.size(); i++) dates.add(sundays.get(i * sundays.size() / maxDates));

        int cards = 0, nullCur = 0, nullTarget = 0, nullInsight = 0;
        int countChecked = 0, countOk = 0, amountChecked = 0, amountOk = 0, weeklyConv = 0, noNumber = 0;
        StringBuilder out = new StringBuilder("date\tcat\tcurrent\ttarget\tinsight\tmonthCount\tavgWon\n");
        for (LocalDate asOf : dates) {
            List<ActionPlan> plans = service.computeActionsAsOf(user, asOf).actions();
            List<EnrichedAction> enriched = enricher.enrich(user, asOf, plans);
            for (EnrichedAction e : enriched) {
                cards++;
                var freq = tools.getCategoryFrequency(
                        e.categoryId(), new ToolContext(Map.of("userId", user, SavingsAnalysisTools.AS_OF, asOf)));
                long count = freq.thisMonth().count();
                long avg = freq.thisMonth().avgAmountPerTransaction();
                long total = freq.thisMonth().totalAmount();
                if (e.currentBehavior() == null) nullCur++;
                if (e.targetBehavior() == null) nullTarget++;
                if (e.contextInsight() == null) nullInsight++;
                String cur = e.currentBehavior();
                if (cur != null) {
                    if (cur.contains("주 ")) weeklyConv++;
                    boolean any = false;
                    Matcher m = COUNT.matcher(cur);
                    while (m.find()) {
                        any = true;
                        countChecked++;
                        if (Long.parseLong(m.group(1).replace(",", "")) == count) countOk++;
                    }
                    Matcher w = WON_MAN.matcher(cur);
                    while (w.find()) {
                        any = true;
                        amountChecked++;
                        long v = Math.round(Double.parseDouble(w.group(1).replace(",", "")) * 10_000);
                        if (near(v, avg) || near(v, total)) amountOk++;
                    }
                    Matcher w2 = WON.matcher(WON_MAN.matcher(cur).replaceAll(""));
                    while (w2.find()) {
                        any = true;
                        amountChecked++;
                        long v = Long.parseLong(w2.group(1).replace(",", ""));
                        if (near(v, avg) || near(v, total)) amountOk++;
                    }
                    if (!any) noNumber++;
                }
                out.append(asOf)
                        .append('\t')
                        .append(e.categoryId())
                        .append('\t')
                        .append(cur)
                        .append('\t')
                        .append(e.targetBehavior())
                        .append('\t')
                        .append(e.contextInsight())
                        .append('\t')
                        .append(count)
                        .append('\t')
                        .append(avg)
                        .append('\n');
            }
        }
        Files.writeString(Path.of(dir, "llm_out.tsv"), out.toString());
        System.out.printf(
                "[#127 LLM 문구] 날짜 %d, 카드 %d | 현재행동 비움 %d, 목표행동 비움 %d, 인사이트 비움 %d | 횟수 표현 %d중 일치 %d | 금액 표현 %d중 근접 %d | '주 N회' 환산 %d | 숫자 없는 현재행동 %d%n",
                dates.size(),
                cards,
                nullCur,
                nullTarget,
                nullInsight,
                countChecked,
                countOk,
                amountChecked,
                amountOk,
                weeklyConv,
                noNumber);
    }

    private static boolean near(long v, long truth) {
        return truth > 0 && Math.abs(v - truth) <= truth * 0.10;
    }
}
