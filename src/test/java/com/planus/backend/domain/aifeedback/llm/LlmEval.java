package com.planus.backend.domain.aifeedback.llm;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.FeedbackContext;
import com.planus.backend.domain.aifeedback.llm.FeedbackRenderer.MonthEndContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 실제 생성 평가 (#201, LLM 평가 자동화 2단계).
 *
 * <p>고정된 합성 분석 재료로 운영 {@link FeedbackRenderer}와 {@link AnthropicLlmClient}를 그대로 돌리고, 코드로 셀 수 있는 지표만 기준선과
 * 비교한다. LLM 판정기는 쓰지 않는다. 사용법과 판정 규칙은 {@code docs/ai-feedback/eval-generation.md}.
 *
 * <pre>
 * ./gradlew llmEval -Pcmd=run -Pout=result.json [-Prepeat=3] [-Pcap=200]
 * ./gradlew llmEval -Pcmd=compare -Pbase=base.json -Pcurrent=result.json -Pout=report.md [-Paa=true]
 * </pre>
 */
public final class LlmEval {

    static final String SCENARIOS = "/eval/generation/scenarios.json";
    static final String RULE = "/eval/generation/rule.json";
    /** CI가 리포트에서 찾아 경고 주석을 다는 표시. */
    static final String WARN_MARK = "⚠️ **기준선보다 나빠짐**";

    private static final int PARALLEL = 3;
    private static final int BOOTSTRAP = 10_000;
    private static final long SEED = 201;

    static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(SerializationFeature.INDENT_OUTPUT);

    private LlmEval() {}

    // ── 파일 형식 ──

    record WeeklyScenario(String id, String risk, GoldenSet.WeeklyContext context) {}

    record MonthEndScenario(String id, String risk, GoldenSet.MonthEndInput context) {}

    record ScenarioFile(String description, List<WeeklyScenario> weekly, List<MonthEndScenario> monthEnd) {}

    /**
     * 판정 규칙. 결과를 보기 전에 고정한다.
     *
     * @param calibrated   A/A 측정으로 기준을 정했는지. false면 경고하지 않는다
     * @param firstPassPp  1차 통과율이 이만큼(%p)보다 더 떨어져야 경고
     * @param fallbackPp   폴백률이 이만큼보다 더 올라야 경고
     * @param correctionPp 첫 문장 보정률이 이만큼보다 더 올라야 경고
     * @param maxErrorRate API 오류로 끝난 렌더가 이 비율을 넘으면 판정하지 않음
     */
    record Rule(
            boolean calibrated,
            double firstPassPp,
            double fallbackPp,
            double correctionPp,
            double maxErrorRate,
            double inputUsdPerMTok,
            double outputUsdPerMTok,
            double cacheWriteUsdPerMTok,
            double cacheReadUsdPerMTok,
            String note) {}

    /** 렌더 하나의 결말. */
    enum Outcome {
        FIRST_PASS,
        RETRY_PASS,
        /** 첫 문장만 코드로 보정 (#144). */
        CORRECTED,
        /** 검사에 모두 걸려 템플릿으로 나감. */
        FALLBACK,
        /** API 오류·빈 응답. 품질 지표에서 뺀다. */
        ERROR
    }

    /**
     * @param rejections 거절된 응답마다 처음 걸린 검사 이름
     * @param rejected 거절된 응답 원문과 이유. 오류인지 검사기 오탐인지 사람이 보고 골든셋으로 옮기려고 남긴다. 예전 결과 파일에는 없어 null일 수 있다
     */
    record Render(Outcome outcome, int calls, List<String> rejections, String text, List<Rejected> rejected) {
        Render(Outcome outcome, int calls, List<String> rejections, String text) {
            this(outcome, calls, rejections, text, List.of());
        }
    }

    record Rejected(String reason, String text) {}

    record ScenarioResult(String id, String risk, String contextHash, String promptHash, List<Render> renders) {

        /** 품질 지표에 쓰는 렌더 (API 오류 제외). */
        List<Render> valid() {
            return renders.stream().filter(r -> r.outcome() != Outcome.ERROR).toList();
        }

        double rate(Outcome o) {
            return valid().stream().filter(r -> r.outcome() == o).count() / (double) valid().size();
        }
    }

    /** @param skippedRenders 호출 상한 때문에 돌리지 못한 렌더 수. 0보다 크면 판정하지 않는다 */
    record Result(
            String commit,
            String model,
            String promptVersion,
            int repeat,
            int callCap,
            int httpRequests,
            int skippedRenders,
            long inputTokens,
            long outputTokens,
            long cacheWriteTokens,
            long cacheReadTokens,
            double estimatedUsd,
            long p50Millis,
            long p95Millis,
            List<ScenarioResult> scenarios) {}

    // ── 실행 ──

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (String s : args) a.put(s.substring(0, s.indexOf('=')), s.substring(s.indexOf('=') + 1));
        switch (require(a, "cmd")) {
            case "run" -> {
                Path out = Path.of(require(a, "out"));
                String key = System.getenv("ANTHROPIC_API_KEY");
                if (key == null || key.isBlank()) throw new IllegalStateException("ANTHROPIC_API_KEY 환경변수가 필요합니다");
                Result r = run(
                        "https://api.anthropic.com",
                        key,
                        Integer.parseInt(a.getOrDefault("repeat", "3")),
                        Integer.parseInt(a.getOrDefault("cap", "200")));
                write(out, MAPPER.writeValueAsString(r));
                System.out.println(summary(r));
                if (r.scenarios().stream().allMatch(s -> s.valid().isEmpty()))
                    throw new IllegalStateException("유효한 렌더가 하나도 없습니다 — API 키·크레딧·호출 상한을 확인하세요");
            }
            case "compare" -> {
                Path out = Path.of(require(a, "out"));
                Result base = a.containsKey("base") ? readResult(Path.of(a.get("base"))) : null;
                Result current = readResult(Path.of(require(a, "current")));
                String md = report(base, current, rule(), Boolean.parseBoolean(a.get("aa")));
                write(out, md);
                System.out.println(md);
            }
            case "check" -> {
                // 기준선으로 저장해도 되는지. 못 쓰면 0이 아닌 값으로 끝나 워크플로가 저장하지 않는다
                String problem = baselineProblem(readResult(Path.of(require(a, "current"))), rule());
                if (problem != null) {
                    System.out.println("기준선으로 쓸 수 없음: " + problem);
                    System.exit(1);
                }
                System.out.println("기준선으로 쓸 수 있음");
            }
            case "replay" -> {
                // 저장된 실제 응답에 지금 검사기를 다시 돌린다. LLM을 부르지 않는다 ($0). 검사기를 바꿀 때 오탐·누락 확인용 (#214)
                Path out = Path.of(require(a, "out"));
                List<Result> results = new ArrayList<>();
                for (String f : require(a, "current").split(",")) results.add(readResult(Path.of(f.strip())));
                String md = replay(results);
                write(out, md);
                System.out.println(md);
            }
            default -> throw new IllegalArgumentException("cmd는 run, compare, check, replay: " + a.get("cmd"));
        }
    }

    private static String require(Map<String, String> a, String key) {
        String v = a.get(key);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("-P" + key + " 값이 필요합니다");
        return v;
    }

    private static void write(Path out, String text) throws IOException {
        if (out.toAbsolutePath().getParent() != null)
            Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, text.replace("\r\n", "\n"), StandardCharsets.UTF_8);
    }

    private static Result readResult(Path p) throws IOException {
        return MAPPER.readValue(p.toFile(), Result.class);
    }

    static ScenarioFile scenarios() throws IOException {
        return resource(SCENARIOS, ScenarioFile.class);
    }

    static Rule rule() throws IOException {
        return resource(RULE, Rule.class);
    }

    private static <T> T resource(String name, Class<T> type) throws IOException {
        try (InputStream in = LlmEval.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("파일 없음: " + name);
            return MAPPER.readValue(in, type);
        }
    }

    /** 시나리오 하나를 돌리는 방법. 주간과 월말의 차이를 가린다. */
    private record Job(
            String id,
            String risk,
            boolean monthEnd,
            String contextHash,
            Object context,
            Function<FeedbackRenderer, String> render,
            Function<FeedbackRenderer, Function<String, String>> check) {}

    /** 모든 시나리오를 {@code repeat}회씩 돌린다. 모델과 최대 토큰은 운영 설정을 읽는다. */
    static Result run(String upstream, String apiKey, int repeat, int cap) throws Exception {
        List<Job> jobs = jobs(scenarios());
        Properties conf = productionConfig();
        String model = conf.getProperty("planus.ai.llm.model");
        Map<String, List<Render>> renders = new LinkedHashMap<>();
        Map<String, String> prompts = Collections.synchronizedMap(new TreeMap<>());
        jobs.forEach(j -> renders.put(j.id(), new ArrayList<>()));
        int skipped = 0;

        try (LlmEvalProxy proxy = new LlmEvalProxy(upstream, cap);
                ExecutorService pool = Executors.newFixedThreadPool(PARALLEL)) {
            AnthropicLlmClient client = new AnthropicLlmClient();
            ReflectionTestUtils.setField(client, "baseUrl", proxy.baseUrl());
            ReflectionTestUtils.setField(client, "apiKey", apiKey);
            ReflectionTestUtils.setField(client, "model", model);
            ReflectionTestUtils.setField(
                    client, "maxTokens", Integer.parseInt(conf.getProperty("planus.ai.llm.max-tokens")));

            // 반복을 바깥에 두어, 상한에 걸려도 뒤쪽 시나리오만 통째로 빠지지 않게 한다
            Map<Future<Render>, String> futures = new LinkedHashMap<>();
            for (int rep = 0; rep < repeat; rep++) {
                for (Job j : jobs) {
                    futures.put(
                            pool.submit(() -> proxy.roomForRender() ? renderOnce(j, client, prompts) : null), j.id());
                }
            }
            for (Map.Entry<Future<Render>, String> f : futures.entrySet()) {
                Render r = get(f.getKey());
                if (r == null) skipped++;
                else renders.get(f.getValue()).add(r);
            }

            Rule rule = rule();
            List<Long> ms = proxy.sortedMillis();
            return new Result(
                    Objects.requireNonNullElse(System.getenv("EVAL_COMMIT"), "local"),
                    model,
                    hash(String.join("\n", prompts.values())),
                    repeat,
                    cap,
                    proxy.requests(),
                    skipped + proxy.refused(),
                    proxy.inputTokens(),
                    proxy.outputTokens(),
                    proxy.cacheWriteTokens(),
                    proxy.cacheReadTokens(),
                    // input_tokens는 캐시에 쓰거나 읽은 토큰을 뺀 나머지다. 셋을 따로 매겨야 비용이 맞다 (#189)
                    proxy.inputTokens() / 1e6 * rule.inputUsdPerMTok()
                            + proxy.cacheWriteTokens() / 1e6 * rule.cacheWriteUsdPerMTok()
                            + proxy.cacheReadTokens() / 1e6 * rule.cacheReadUsdPerMTok()
                            + proxy.outputTokens() / 1e6 * rule.outputUsdPerMTok(),
                    percentile(ms, 0.5),
                    percentile(ms, 0.95),
                    jobs.stream()
                            .map(j -> new ScenarioResult(
                                    j.id(),
                                    j.risk(),
                                    j.contextHash(),
                                    prompts.getOrDefault(j.id(), ""),
                                    renders.get(j.id())))
                            .toList());
        }
    }

    private static Render get(Future<Render> f) throws Exception {
        try {
            return f.get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception x ? x : e;
        }
    }

    private static List<Job> jobs(ScenarioFile file) throws IOException {
        List<Job> jobs = new ArrayList<>();
        for (WeeklyScenario s : file.weekly()) {
            FeedbackContext c = s.context().toContext();
            jobs.add(new Job(
                    s.id(),
                    s.risk(),
                    false,
                    contextHash(s.context()),
                    s.context(),
                    r -> r.render(c).text(),
                    // 렌더러와 같이, 행동 문장을 코드가 붙이는 주는 앞 두 문장만 검사한다 (#146)
                    r -> t -> r.firstFailure(
                            FeedbackRenderer.codeActionMode(c) ? FeedbackRenderer.leadSentences(t) : t, c)));
        }
        for (MonthEndScenario s : file.monthEnd()) {
            MonthEndContext c = s.context().toContext();
            jobs.add(new Job(
                    s.id(),
                    s.risk(),
                    true,
                    contextHash(s.context()),
                    s.context(),
                    r -> r.renderMonthEnd(c).text(),
                    r -> t -> r.monthEndFailure(t, c)));
        }
        return jobs;
    }

    private static Render renderOnce(Job job, LlmClient client, Map<String, String> prompts) {
        List<String> responses = new ArrayList<>();
        boolean[] failed = {false}; // API 오류나 빈 응답이 한 번이라도 있었는지
        LlmRenderMeter meter = new LlmRenderMeter();
        // 렌더러가 캐시 지점을 나눠 부르는 호출(#189)도 실제 클라이언트까지 그대로 넘긴다
        LlmClient recording = meter.wrap(new LlmClient() {
            @Override
            public String complete(String system, String user) {
                return call(system, user, () -> client.complete(system, user));
            }

            @Override
            public String complete(String stableSystem, String variableSystem, String user) {
                return call(
                        stableSystem + variableSystem, user, () -> client.complete(stableSystem, variableSystem, user));
            }

            private String call(String system, String user, java.util.function.Supplier<String> send) {
                prompts.putIfAbsent(job.id(), hash(system + "\n" + user)); // 첫 시도의 프롬프트 (재시도에는 거절 이유가 붙는다)
                String out;
                try {
                    out = send.get();
                } catch (RuntimeException e) {
                    failed[0] = true;
                    throw e;
                }
                if (out == null || out.isBlank()) failed[0] = true;
                responses.add(out);
                return out;
            }
        });
        FeedbackRenderer renderer = new FeedbackRenderer(provider(recording));
        meter.begin();
        String text = job.render().apply(renderer);
        meter.end(text, job.id());

        // 계측기의 첫 문장 보정은 문장 끝이 같은지로만 본다. 템플릿의 끝이 거절된 응답의 끝과 같으면 오류·폴백도 보정으로 센다 (CodeRabbit).
        // 그래서 통과가 아니면 API 오류를 먼저 보고, 보정은 그 경로가 있는 주간에만 인정한다
        Outcome outcome;
        if (meter.passedAt(1) > 0) outcome = Outcome.FIRST_PASS;
        else if (meter.llmTextUsed() > 0) outcome = Outcome.RETRY_PASS;
        else if (failed[0] || meter.fallbackError() > 0) outcome = Outcome.ERROR;
        else if (!job.monthEnd() && meter.firstSentenceCorrected() > 0) outcome = Outcome.CORRECTED;
        else outcome = Outcome.FALLBACK;

        Function<String, String> check = job.check().apply(renderer);
        List<Rejected> rejected = new ArrayList<>();
        for (String t : responses) {
            if (t == null || t.isBlank()) continue;
            String reason = check.apply(t);
            if (reason != null) rejected.add(new Rejected(reason, t));
        }
        List<String> rejections = rejected.stream().map(Rejected::reason).toList();
        return new Render(outcome, meter.totalCalls(), rejections, text, rejected);
    }

    /**
     * 결과 JSON에 남은 응답을 지금 검사기로 다시 판정한다. 통과했던 응답(최종 텍스트)이 이제 거절되는지, 거절됐던 응답(rejected 원문)이 이제 통과하는지 센다.
     * 재료가 바뀐 시나리오는 건너뛴다.
     */
    static String replay(List<Result> results) throws IOException {
        Map<String, Job> jobs = new LinkedHashMap<>();
        for (Job j : jobs(scenarios())) jobs.put(j.id(), j);
        FeedbackRenderer renderer = new FeedbackRenderer(provider((system, user) -> {
            throw new IllegalStateException("replay는 LLM을 부르지 않는다");
        }));
        int passed = 0, rejected = 0, skipped = 0;
        Map<String, Integer> nowRejected = new TreeMap<>();
        List<String> examples = new ArrayList<>();
        List<String> nowPassing = new ArrayList<>();
        for (Result r : results) {
            for (ScenarioResult s : r.scenarios()) {
                Job j = jobs.get(s.id());
                if (j == null || !(j.contextHash().equals(s.contextHash()) || legacyHashMatches(j, s))) {
                    skipped += s.renders().size();
                    continue;
                }
                Function<String, String> check = j.check().apply(renderer);
                for (Render x : s.renders()) {
                    if (x.outcome() == Outcome.FIRST_PASS || x.outcome() == Outcome.RETRY_PASS) {
                        passed++;
                        String reason = check.apply(x.text());
                        if (reason != null) {
                            nowRejected.merge(reason, 1, Integer::sum);
                            examples.add("| " + s.id() + " | " + reason + " | "
                                    + x.text().replace("|", "\\|") + " |");
                        }
                    }
                    for (Rejected y : x.rejected() == null ? List.<Rejected>of() : x.rejected()) {
                        rejected++;
                        if (check.apply(y.text()) == null)
                            nowPassing.add("| " + s.id() + " | " + y.reason() + " | "
                                    + y.text().replace("|", "\\|") + " |");
                    }
                }
            }
        }
        int newlyRejected =
                nowRejected.values().stream().mapToInt(Integer::intValue).sum();
        StringBuilder sb = new StringBuilder("## 저장된 응답 다시 판정\n\n");
        sb.append("- 통과했던 응답 ")
                .append(passed)
                .append("개 중 지금 거절 ")
                .append(newlyRejected)
                .append("개\n");
        sb.append("- 거절됐던 응답 ")
                .append(rejected)
                .append("개 중 지금 통과 ")
                .append(nowPassing.size())
                .append("개\n");
        if (skipped > 0) sb.append("- 재료가 바뀌어 건너뛴 렌더 ").append(skipped).append("개\n");
        if (!examples.isEmpty()) {
            sb.append("\n### 이제 거절되는 응답\n\n| 시나리오 | 이유 | 응답 |\n|---|---|---|\n");
            examples.forEach(e -> sb.append(e).append("\n"));
        }
        if (!nowPassing.isEmpty()) {
            sb.append("\n### 이제 통과하는 응답\n\n| 시나리오 | 그때 이유 | 응답 |\n|---|---|---|\n");
            nowPassing.forEach(e -> sb.append(e).append("\n"));
        }
        return sb.toString();
    }

    /** #212 전에 Windows에서 잰 결과는 재료 해시에 CRLF가 들어 있다. */
    private static boolean legacyHashMatches(Job j, ScenarioResult s) throws IOException {
        String lf = MAPPER.writeValueAsString(j.context()).replace("\r\n", "\n");
        return hash(lf.replace("\n", "\r\n")).equals(s.contextHash());
    }

    private static ObjectProvider<LlmClient> provider(LlmClient client) {
        return new ObjectProvider<>() {
            @Override
            public LlmClient getObject() {
                return client;
            }

            @Override
            public LlmClient getObject(Object... args) {
                return client;
            }

            @Override
            public LlmClient getIfAvailable() {
                return client;
            }

            @Override
            public LlmClient getIfUnique() {
                return client;
            }
        };
    }

    private static Properties productionConfig() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application-aifeedback.yml"));
        return yaml.getObject();
    }

    // ── 비교 ──

    /**
     * 시나리오 단위로 짝지은 차이. 같은 시나리오의 반복은 서로 독립이 아니므로 시나리오 평균을 한 점으로 보고, 구간은 시나리오를 다시 뽑는 부트스트랩으로 구한다.
     *
     * @param meanPp 평균 차이 (%p, 현재 - 기준선)
     */
    record Diff(double basePct, double currentPct, double meanPp, double lowPp, double highPp) {}

    static Diff diff(List<ScenarioResult> base, List<ScenarioResult> cur, ToDoubleFunction<ScenarioResult> metric) {
        int n = base.size();
        double[] d = new double[n];
        double b = 0;
        double c = 0;
        for (int i = 0; i < n; i++) {
            double x = 100 * metric.applyAsDouble(base.get(i));
            double y = 100 * metric.applyAsDouble(cur.get(i));
            b += x / n;
            c += y / n;
            d[i] = y - x;
        }
        Random rnd = new Random(SEED);
        double[] means = new double[BOOTSTRAP];
        for (int k = 0; k < BOOTSTRAP; k++) {
            double sum = 0;
            for (int i = 0; i < n; i++) sum += d[rnd.nextInt(n)];
            means[k] = sum / n;
        }
        Arrays.sort(means);
        return new Diff(b, c, c - b, means[(int) (BOOTSTRAP * 0.025)], means[(int) (BOOTSTRAP * 0.975) - 1]);
    }

    /** 나빠졌다고 볼지 — 구간이 0을 넘지 않고, 차이가 기준보다 커야 한다. */
    static boolean worse(Diff d, boolean higherIsBetter, double minPp) {
        return higherIsBetter ? d.highPp() < 0 && -d.meanPp() > minPp : d.lowPp() > 0 && d.meanPp() > minPp;
    }

    /** 판정에 쓸 수 없는 결과인 이유, 쓸 수 있으면 null. 불완전한 결과가 기준선이 되면 이후 PR 비교가 모두 판정 불가가 된다 (CodeRabbit). */
    static String baselineProblem(Result r, Rule rule) {
        List<String> p = new ArrayList<>();
        if (r.skippedRenders() > 0) p.add("호출 상한으로 못 돌린 렌더 " + r.skippedRenders() + "개");
        if (errorRate(r) > rule.maxErrorRate())
            p.add(String.format("API 오류 %.0f%% (허용 %.0f%%)", errorRate(r) * 100, rule.maxErrorRate() * 100));
        return p.isEmpty() ? null : String.join(", ", p);
    }

    static double errorRate(Result r) {
        long all = r.scenarios().stream().mapToLong(s -> s.renders().size()).sum();
        long err = r.scenarios().stream()
                .flatMap(s -> s.renders().stream())
                .filter(x -> x.outcome() == Outcome.ERROR)
                .count();
        return all == 0 ? 1 : err / (double) all;
    }

    /** PR 코멘트에 넣을 결과표. 기준선이 없으면 현재 값만 보여준다. */
    static String report(Result base, Result cur, Rule rule, boolean aa) {
        StringBuilder sb = new StringBuilder("## LLM 생성 평가 (#201)" + (aa ? " — A/A" : "") + "\n\n");
        if (base == null) {
            sb.append("기준선이 아직 없어 현재 값만 보여줍니다.\n\n");
            String problem = baselineProblem(cur, rule);
            if (problem != null)
                sb.append("⚠️ **이 결과는 판정에 쓸 수 없습니다**: ").append(problem).append("\n\n");
            sb.append(summary(cur));
            return sb.append(rejections(null, cur)).append(notPassed(cur)).toString();
        }

        Map<String, ScenarioResult> byId = new HashMap<>();
        base.scenarios().forEach(s -> byId.put(s.id(), s));
        List<ScenarioResult> b = new ArrayList<>();
        List<ScenarioResult> c = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        int promptChanged = 0;
        for (ScenarioResult s : cur.scenarios()) {
            ScenarioResult o = byId.remove(s.id());
            // 재료가 바뀐 시나리오는 비교하지 않는다
            if (o == null
                    || !o.contextHash().equals(s.contextHash())
                    || o.valid().isEmpty()
                    || s.valid().isEmpty()) {
                excluded.add(s.id());
                continue;
            }
            b.add(o);
            c.add(s);
            if (!o.promptHash().equals(s.promptHash())) promptChanged++;
        }
        excluded.addAll(byId.keySet());

        if (b.isEmpty()) {
            sb.append("기준선과 짝지을 수 있는 시나리오가 없어 현재 값만 보여줍니다.\n\n").append(summary(cur));
            return sb.append(rejections(null, cur)).append(notPassed(cur)).toString();
        }

        Diff first = diff(b, c, s -> s.rate(Outcome.FIRST_PASS));
        Diff fallback = diff(b, c, s -> s.rate(Outcome.FALLBACK));
        Diff corrected = diff(b, c, s -> s.rate(Outcome.CORRECTED));

        List<String> invalid = new ArrayList<>();
        if (base.skippedRenders() > 0 || cur.skippedRenders() > 0) invalid.add("호출 상한에 걸려 일부를 돌리지 못함");
        if (errorRate(base) > rule.maxErrorRate() || errorRate(cur) > rule.maxErrorRate()) invalid.add("API 오류가 많음");
        if (!base.model().equals(cur.model())) invalid.add("모델이 다름 (" + base.model() + " → " + cur.model() + ")");
        List<String> worse = new ArrayList<>();
        if (worse(first, true, rule.firstPassPp())) worse.add("1차 통과율");
        if (worse(fallback, false, rule.fallbackPp())) worse.add("템플릿 폴백률");
        if (worse(corrected, false, rule.correctionPp())) worse.add("첫 문장 보정률");

        if (aa) sb.append("같은 코드를 두 번 잰 결과입니다. 차이는 자연 변동입니다.");
        else if (!invalid.isEmpty()) sb.append("**판정하지 않음**: ").append(String.join(", ", invalid));
        else if (!rule.calibrated()) sb.append("**참고용**: A/A 측정으로 기준을 정하기 전이라 경고하지 않습니다.");
        else if (worse.isEmpty()) sb.append("기준선보다 나빠졌다고 볼 근거가 없습니다.");
        else sb.append(WARN_MARK).append(": ").append(String.join(", ", worse)).append(" (PR을 막지는 않습니다)");

        sb.append("\n\n| 지표 (시나리오 평균) | 기준선 | 현재 | 차이 (95% 구간) |\n|---|---|---|---|\n");
        row(sb, "1차 통과율", first);
        row(sb, "템플릿 폴백률", fallback);
        row(sb, "첫 문장 보정률", corrected);
        plain(sb, "렌더당 LLM 호출", "%.2f", callsPerRender(b), callsPerRender(c));
        plain(sb, "지연 p50 (초)", "%.1f", base.p50Millis() / 1000.0, cur.p50Millis() / 1000.0);
        plain(sb, "지연 p95 (초)", "%.1f", base.p95Millis() / 1000.0, cur.p95Millis() / 1000.0);
        plain(sb, "추정 비용 (USD)", "%.2f", base.estimatedUsd(), cur.estimatedUsd());

        sb.append("\n- 비교한 시나리오 ")
                .append(b.size())
                .append("개 × ")
                .append(cur.repeat())
                .append("회, 이 중 프롬프트가 달라진 시나리오 ")
                .append(promptChanged)
                .append("개\n");
        if (!excluded.isEmpty())
            sb.append("- 비교에서 뺀 시나리오: ").append(String.join(", ", excluded)).append(" (추가·삭제·재료 변경 또는 유효한 결과 없음)\n");
        sb.append("- 기준선 `")
                .append(shortSha(base.commit()))
                .append("`, 현재 `")
                .append(shortSha(cur.commit()))
                .append("`, 모델 `")
                .append(cur.model())
                .append("`, API 요청 ")
                .append(cur.httpRequests())
                .append("/")
                .append(cur.callCap())
                .append("회\n");
        if (aa) {
            sb.append(String.format(
                    "- 규칙에 넣을 기준 (max(5.0, |차이|)): firstPassPp %.1f, fallbackPp %.1f, correctionPp %.1f%n",
                    threshold(first.meanPp()), threshold(fallback.meanPp()), threshold(corrected.meanPp())));
        }
        return sb.append(rejections(base, cur)).append(notPassed(cur)).toString();
    }

    private static void row(StringBuilder sb, String name, Diff d) {
        sb.append(String.format(
                "| %s | %.1f%% | %.1f%% | %+.1f%%p (%+.1f ~ %+.1f) |%n",
                name, d.basePct(), d.currentPct(), d.meanPp(), d.lowPp(), d.highPp()));
    }

    private static void plain(StringBuilder sb, String name, String fmt, double b, double c) {
        sb.append("| ").append(name).append(" | ").append(String.format(fmt, b)).append(" | ");
        sb.append(String.format(fmt, c)).append(" | ").append(String.format(fmt.replace("%", "%+"), c - b));
        sb.append(" |\n");
    }

    private static double callsPerRender(List<ScenarioResult> list) {
        return list.stream()
                .flatMap(s -> s.valid().stream())
                .mapToInt(Render::calls)
                .average()
                .orElse(0);
    }

    static String summary(Result r) {
        List<Render> valid =
                r.scenarios().stream().flatMap(s -> s.valid().stream()).toList();
        StringBuilder sb = new StringBuilder("| 지표 | 값 |\n|---|---|\n");
        for (Map.Entry<String, Outcome> e : List.of(
                Map.entry("1차 통과", Outcome.FIRST_PASS),
                Map.entry("템플릿 폴백", Outcome.FALLBACK),
                Map.entry("첫 문장 보정", Outcome.CORRECTED))) {
            long n = valid.stream().filter(x -> x.outcome() == e.getValue()).count();
            sb.append("| ")
                    .append(e.getKey())
                    .append(" | ")
                    .append(n)
                    .append(" / ")
                    .append(valid.size());
            sb.append(" |\n");
        }
        sb.append(String.format("| 렌더당 LLM 호출 | %.2f |%n", callsPerRender(r.scenarios())));
        sb.append(String.format("| 지연 p50 / p95 (초) | %.1f / %.1f |%n", r.p50Millis() / 1e3, r.p95Millis() / 1e3));
        sb.append(String.format(
                "| 토큰 입력 / 출력 | %,d / %,d (추정 $%.2f) |%n", r.inputTokens(), r.outputTokens(), r.estimatedUsd()));
        sb.append(String.format("| 캐시 쓰기 / 읽기 토큰 | %,d / %,d |%n", r.cacheWriteTokens(), r.cacheReadTokens()));
        sb.append(String.format("| API 요청 | %d (상한 %d) |%n", r.httpRequests(), r.callCap()));
        long errors = r.scenarios().stream()
                .mapToLong(s -> s.renders().size() - s.valid().size())
                .sum();
        sb.append("| API 오류로 뺀 렌더 / 상한으로 못 돌린 렌더 | ")
                .append(errors)
                .append(" / ")
                .append(r.skippedRenders());
        return sb.append(" |\n").toString();
    }

    private static String rejections(Result base, Result cur) {
        Map<String, long[]> n = new TreeMap<>();
        if (base != null) count(base, n, 0);
        count(cur, n, 1);
        if (n.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n<details><summary>거절 이유 분포</summary>\n\n");
        sb.append(base == null ? "| 검사 | 현재 |\n|---|---|\n" : "| 검사 | 기준선 | 현재 |\n|---|---|---|\n");
        n.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[1], x.getValue()[1]))
                .forEach(e -> sb.append("| ")
                        .append(e.getKey())
                        .append(base == null ? "" : " | " + e.getValue()[0])
                        .append(" | ")
                        .append(e.getValue()[1])
                        .append(" |\n"));
        return sb.append("\n</details>\n").toString();
    }

    private static void count(Result r, Map<String, long[]> n, int slot) {
        r.scenarios().stream()
                .flatMap(s -> s.renders().stream())
                .flatMap(x -> x.rejections().stream())
                .forEach(k -> n.computeIfAbsent(k, z -> new long[2])[slot]++);
    }

    /** 1차에 통과하지 못한 시나리오. 어떤 위험에서 막히는지 보여준다. */
    private static String notPassed(Result cur) {
        StringBuilder rows = new StringBuilder();
        for (ScenarioResult s : cur.scenarios()) {
            long first = s.valid().stream()
                    .filter(r -> r.outcome() == Outcome.FIRST_PASS)
                    .count();
            if (first == s.valid().size()) continue;
            rows.append("| ").append(s.id()).append(" | ").append(s.risk()).append(" | ");
            rows.append(first).append(" / ").append(s.valid().size()).append(" | ");
            rows.append(String.join(
                    ", ",
                    s.renders().stream()
                            .flatMap(r -> r.rejections().stream())
                            .distinct()
                            .toList()));
            rows.append(" |\n");
        }
        if (rows.isEmpty()) return "";
        return "\n<details><summary>1차에 통과하지 못한 시나리오</summary>\n\n| 시나리오 | 보려는 위험 | 1차 통과 | 거절 이유 |\n|---|---|---|---|\n"
                + rows + "\n</details>\n";
    }

    /**
     * A/A 차이로 정하는 기준. 0.1%p 단위로 <b>올린다</b> — 반올림하면 8.33%p가 8.3이 되어, 기준을 정한 A/A 결과끼리 비교해도 경고가 떴다 (#201).
     */
    static double threshold(double aaDiffPp) {
        return Math.max(5.0, Math.ceil(Math.abs(aaDiffPp) * 10 - 1e-9) / 10);
    }

    private static String shortSha(String s) {
        return s.length() > 7 ? s.substring(0, 7) : s;
    }

    private static long percentile(List<Long> sorted, double p) {
        return sorted.isEmpty() ? 0 : sorted.get((int) Math.ceil(p * sorted.size()) - 1);
    }

    /**
     * 시나리오 재료의 해시. 들여쓴 JSON은 OS 줄바꿈을 쓰므로 LF로 맞춘다. 맞추지 않으면 Windows에서 잰 결과와
     * CI(Linux) 기준선의 해시가 모두 달라 비교할 시나리오가 하나도 남지 않는다. CI 해시는 그대로다.
     */
    static String contextHash(Object context) throws IOException {
        return jsonHash(MAPPER.writeValueAsString(context));
    }

    /** 줄바꿈을 LF로 맞춘 JSON의 해시. CI(Linux)에는 CRLF가 없어도 테스트가 CRLF 경로를 지나도록 따로 둔다 (CodeRabbit). */
    static String jsonHash(String json) {
        return hash(json.replace("\r\n", "\n"));
    }

    static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
