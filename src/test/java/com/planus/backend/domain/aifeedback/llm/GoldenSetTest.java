package com.planus.backend.domain.aifeedback.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.planus.backend.domain.aifeedback.llm.GoldenSet.Case;
import com.planus.backend.domain.aifeedback.llm.GoldenSet.Expect;
import com.planus.backend.domain.aifeedback.llm.GoldenSet.Status;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 검사기 골든셋 회귀 테스트 (#198).
 *
 * <p>과거 실험에서 판정된 오류 문장과 검사기 오탐 문장을 <b>검사 전체 순서</b>({@code firstFailure}, {@code monthEndFailure})에 넣어 기대대로
 * 거절·통과하는지 본다. 검사 하나만 부르는 단위 테스트와 달리, 새 검사가 앞에서 정상 문장을 막거나 거절 이유가 바뀌는 회귀도 잡는다. LLM은 부르지 않는다.
 *
 * <p>KNOWN_MISS 사례는 실패로 두지 않고 리포트에만 남긴다. 그 사례가 기대대로 판정되기 시작하면 리포트에 {@code 이제 기대대로 판정됨}을 적어 표시를
 * 고치게 한다.
 *
 * <p>리포트: {@code build/reports/eval/golden.md}. CI(DEV CI/CD)가 Job Summary에 붙이고, known-miss가 해소되면 경고를 낸다.
 */
class GoldenSetTest {

    static final String WEEKLY = "/eval/golden/weekly.json";
    static final String MONTH_END = "/eval/golden/month-end.json";

    /** 판정 기준서의 X 유형 코드와 형식(#175). */
    static final Set<String> TYPES = Set.of("숫자출처", "대상기준", "기간", "절약효과", "사실반대", "건수", "내부용어", "톤", "원인", "형식", "기타");

    /** {@code firstFailure}가 돌려주는 거절 이유. */
    static final Set<String> WEEKLY_REASONS = Set.of(
            "숫자",
            "거래처 건수",
            "체념 표현",
            "출력 형식",
            "내부 용어·기간 표기",
            "비율 대상",
            "속도 방향",
            "평소 기준",
            "사실과 반대 표현",
            "'각각' 금액",
            "절약 금액",
            "절약 효과 범위",
            "가장 큰 항목",
            "시점",
            "큰 부분",
            "부정 감정",
            "첫 문장 총지출");

    /** {@code monthEndFailure}가 돌려주는 거절 이유. */
    static final Set<String> MONTH_END_REASONS = Set.of("숫자", "출력 형식", "결산 표현", "결산 대상", "결산 행동 금액");

    @SuppressWarnings("unchecked")
    private static final FeedbackRenderer RENDERER = new FeedbackRenderer(mock(ObjectProvider.class));

    /** 리포트용 판정 결과. 동적 테스트가 끝난 뒤 {@link #writeReport()}가 모은다. */
    private static final List<Outcome> OUTCOMES = new ArrayList<>();

    record Outcome(String kind, Case c, String actual) {

        boolean rejected() {
            return actual != null;
        }

        /** 기대한 판정과 같은지 — REJECT는 거절 이유까지(적었으면) 같아야 한다. */
        boolean asExpected() {
            if (c.expect() == Expect.PASS) return !rejected();
            return rejected() && (c.reason() == null || c.reason().equals(actual));
        }
    }

    @TestFactory
    @DisplayName("주간 피드백 골든셋")
    Stream<DynamicTest> weekly() {
        GoldenSet.WeeklyFile file = GoldenSet.loadWeekly(WEEKLY);
        return run("주간", file.cases(), id -> {
            GoldenSet.WeeklyContext ctx = file.contexts().get(id);
            return ctx == null ? null : text -> RENDERER.firstFailure(text, ctx.toContext());
        });
    }

    @TestFactory
    @DisplayName("월말 결산 골든셋")
    Stream<DynamicTest> monthEnd() {
        GoldenSet.MonthEndFile file = GoldenSet.loadMonthEnd(MONTH_END);
        return run("월말", file.cases(), id -> {
            GoldenSet.MonthEndInput ctx = file.contexts().get(id);
            return ctx == null ? null : text -> RENDERER.monthEndFailure(text, ctx.toContext());
        });
    }

    private static Stream<DynamicTest> run(
            String kind, List<Case> cases, Function<String, Function<String, String>> checkerFor) {
        return cases.stream()
                .map(c -> DynamicTest.dynamicTest(label(c), () -> {
                    Function<String, String> checker = checkerFor.apply(c.context());
                    assertThat(checker)
                            .as("%s: 분석 재료 '%s'가 없음", c.id(), c.context())
                            .isNotNull();
                    Outcome o = new Outcome(kind, c, checker.apply(c.text()));
                    synchronized (OUTCOMES) {
                        OUTCOMES.add(o);
                    }
                    if (c.statusOrDefault() == Status.KNOWN_MISS) return; // 기록만 한다
                    assertThat(o.asExpected())
                            .as(
                                    "%s (%s, %s): 기대 %s%s, 실제 %s — %s",
                                    c.id(),
                                    c.source(),
                                    c.type(),
                                    c.expect(),
                                    c.reason() == null ? "" : "(" + c.reason() + ")",
                                    o.rejected() ? "거절(" + o.actual() + ")" : "통과",
                                    c.text())
                            .isTrue();
                }));
    }

    private static String label(Case c) {
        String tag = c.statusOrDefault() == Status.KNOWN_MISS ? " [known-miss]" : "";
        return c.id() + " " + c.type() + " " + c.expect() + tag + " — " + c.source();
    }

    // ── 파일 형식 검사 ──

    @Test
    @DisplayName("골든셋 파일 형식 — ID 유일, 유형·이유·재료 이름이 정해진 값, REJECT는 이유를 적고, 검사마다 거절 사례가 있다")
    void fileIsWellFormed() {
        GoldenSet.WeeklyFile w = GoldenSet.loadWeekly(WEEKLY);
        GoldenSet.MonthEndFile m = GoldenSet.loadMonthEnd(MONTH_END);
        checkCases(w.cases(), w.contexts().keySet(), WEEKLY_REASONS);
        checkCases(m.cases(), m.contexts().keySet(), MONTH_END_REASONS);
        // 검사마다 지키는 사례가 있어야 한다 — 새 검사를 넣으면 골든셋에도 사례를 넣게 한다
        assertEveryReasonCovered(w.cases(), WEEKLY_REASONS);
        assertEveryReasonCovered(m.cases(), MONTH_END_REASONS);

        Set<String> ids = new HashSet<>();
        Stream.concat(w.cases().stream(), m.cases().stream())
                .forEach(c -> assertThat(ids.add(c.id())).as("중복 ID %s", c.id()).isTrue());
        // 이슈 #198 완료 기준: 전체 40건 이상
        assertThat(ids).hasSizeGreaterThanOrEqualTo(40);
    }

    private static void assertEveryReasonCovered(List<Case> cases, Set<String> reasons) {
        Set<String> covered = new HashSet<>();
        cases.stream()
                .filter(c -> c.expect() == Expect.REJECT && c.statusOrDefault() == Status.ACTIVE)
                .forEach(c -> covered.add(c.reason()));
        assertThat(covered).as("ACTIVE 거절 사례가 없는 검사").containsAll(reasons);
    }

    private static void checkCases(List<Case> cases, Set<String> contexts, Set<String> reasons) {
        for (Case c : cases) {
            assertThat(c.id()).as("ID 없음: %s", c.text()).isNotBlank();
            assertThat(c.source()).as("%s 출처", c.id()).isNotBlank();
            assertThat(c.text()).as("%s 문장", c.id()).isNotBlank();
            assertThat(c.expect()).as("%s 기대 판정", c.id()).isNotNull();
            assertThat(TYPES).as("%s 유형", c.id()).contains(c.type());
            assertThat(contexts).as("%s 분석 재료", c.id()).contains(c.context());
            if (c.reason() != null) assertThat(reasons).as("%s 거절 이유", c.id()).contains(c.reason());
            if (c.expect() == Expect.REJECT && c.statusOrDefault() == Status.ACTIVE)
                assertThat(c.reason())
                        .as("%s: ACTIVE REJECT는 기대 이유를 적는다", c.id())
                        .isNotNull();
            if (c.expect() == Expect.PASS)
                assertThat(c.reason()).as("%s: PASS에는 이유가 없다", c.id()).isNull();
            if (c.statusOrDefault() == Status.KNOWN_MISS)
                assertThat(c.note()).as("%s: KNOWN_MISS는 왜 못 잡는지 적는다", c.id()).isNotBlank();
        }
    }

    // ── 리포트 ──

    @AfterAll
    static void writeReport() throws IOException {
        if (OUTCOMES.isEmpty()) return;
        String md = report(OUTCOMES);
        Path out = Path.of("build", "reports", "eval", "golden.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md, StandardCharsets.UTF_8);
    }

    /** 유형별 결과표와 어긋난 사례 목록. */
    static String report(List<Outcome> outcomes) {
        List<Outcome> sorted = outcomes.stream()
                .sorted((a, b) -> a.c().id().compareTo(b.c().id()))
                .toList();
        StringBuilder sb = new StringBuilder();
        sb.append("## 검사기 골든셋 (#198)\n\n");

        long active = sorted.stream()
                .filter(o -> o.c().statusOrDefault() == Status.ACTIVE)
                .count();
        long activeOk = sorted.stream()
                .filter(o -> o.c().statusOrDefault() == Status.ACTIVE && o.asExpected())
                .count();
        long known = sorted.size() - active;
        sb.append("- 사례 ")
                .append(sorted.size())
                .append("건 (주간 ")
                .append(sorted.stream().filter(o -> o.kind().equals("주간")).count())
                .append(", 월말 ")
                .append(sorted.stream().filter(o -> o.kind().equals("월말")).count())
                .append(")\n");
        sb.append("- ACTIVE ")
                .append(activeOk)
                .append('/')
                .append(active)
                .append(" 기대대로")
                .append(activeOk == active ? "" : " — **회귀 있음**")
                .append('\n');
        sb.append("- KNOWN_MISS ").append(known).append("건 (실패로 두지 않음)\n\n");

        sb.append("| 유형 | 거절해야 함: 잡음 / 전체 | 통과해야 함: 오탐 / 전체 | known-miss |\n");
        sb.append("|---|---|---|---|\n");
        Map<String, int[]> byType = new TreeMap<>();
        for (Outcome o : sorted) {
            // [잡음, 거절 대상, 오탐, 통과 대상, known-miss]
            int[] r = byType.computeIfAbsent(o.c().type(), k -> new int[5]);
            if (o.c().statusOrDefault() == Status.KNOWN_MISS) {
                r[4]++;
                continue;
            }
            if (o.c().expect() == Expect.REJECT) {
                r[1]++;
                if (o.asExpected()) r[0]++;
            } else {
                r[3]++;
                if (o.rejected()) r[2]++;
            }
        }
        byType.forEach((type, r) -> sb.append("| ")
                .append(type)
                .append(" | ")
                .append(r[1] == 0 ? "-" : r[0] + " / " + r[1])
                .append(" | ")
                .append(r[3] == 0 ? "-" : r[2] + " / " + r[3])
                .append(" | ")
                .append(r[4] == 0 ? "-" : String.valueOf(r[4]))
                .append(" |\n"));

        List<Outcome> broken = sorted.stream()
                .filter(o -> o.c().statusOrDefault() == Status.ACTIVE && !o.asExpected())
                .toList();
        if (!broken.isEmpty()) {
            sb.append("\n### 기대와 다른 사례\n\n");
            broken.forEach(o -> sb.append(line(o)));
        }

        sb.append("\n### known-miss\n\n");
        sorted.stream()
                .filter(o -> o.c().statusOrDefault() == Status.KNOWN_MISS)
                .forEach(o -> sb.append(line(o))
                        .append(o.asExpected() ? "  - **이제 기대대로 판정됨 — 표시를 지울 것**\n" : "")
                        .append("  - ")
                        .append(o.c().note())
                        .append('\n'));
        return sb.toString();
    }

    private static String line(Outcome o) {
        Case c = o.c();
        return "- `" + c.id() + "` " + c.type() + " · " + c.source() + " — 기대 " + c.expect()
                + (c.reason() == null ? "" : "(" + c.reason() + ")") + ", 실제 "
                + (o.rejected() ? "거절(" + o.actual() + ")" : "통과") + "\n  > "
                + Objects.toString(c.text()).replace("\n", "⏎")
                + "\n";
    }
}
