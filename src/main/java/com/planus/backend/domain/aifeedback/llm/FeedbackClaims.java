package com.planus.backend.domain.aifeedback.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 주간 피드백의 구조화 출력 (#170). LLM이 문장마다 그 문장이 하는 주장(무엇의 금액인지, 무엇이 가장 컸는지, 몇 주 연속인지)을 함께 낸다.
 *
 * <p>자유 문장에서 "이 숫자가 무엇을 가리키는지"를 추측하던 정규식 검사와 달리, 주장이 가리키는 대상을 LLM이 밝히고 코드는 그 대상의 값과 대조만
 * 한다({@link ClaimVerifier}).
 *
 * @param sentences 사용자에게 보일 문장들, 순서대로
 */
public record FeedbackClaims(List<Sentence> sentences) {

    /** 주장 종류. */
    public enum Type {
        /** 금액 — subject(와 category·emotion)가 가리키는 값 */
        AMOUNT,
        /** '가장 컸다' — subject는 LARGEST_TRANSACTION 또는 LARGEST_CATEGORY */
        LARGEST,
        /** 'N주 연속 초과' — category와 weeks */
        STREAK
    }

    /** 주장이 가리키는 대상. 설명은 시스템 프롬프트({@link #RULES})에 있다. */
    public enum Subject {
        WEEK_TOTAL,
        PREV_WEEK_TOTAL,
        USUAL_WEEK,
        WEEK_VS_USUAL,
        MONTH_END_PREDICTED,
        BUDGET,
        SAVINGS_GAP,
        CATEGORY_WEEK,
        CATEGORY_OVER,
        TRANSACTION,
        EMOTION_WEEK,
        LARGEST_TRANSACTION,
        LARGEST_CATEGORY,
        OTHER
    }

    /**
     * @param type 주장 종류
     * @param subject 가리키는 대상 (STREAK이면 null)
     * @param category 카테고리 이름 (대상이 카테고리에 묶일 때)
     * @param emotion 감정 코드 (EMOTION_WEEK일 때)
     * @param value 문장에 쓴 금액(원), AMOUNT일 때
     * @param weeks 연속 주수, STREAK일 때
     */
    public record Claim(Type type, Subject subject, String category, String emotion, Long value, Integer weeks) {}

    public record Sentence(String text, List<Claim> claims) {}

    /** 문장들을 이어 붙인 사용자용 텍스트. */
    public String text() {
        return sentences.stream().map(Sentence::text).map(String::strip).collect(Collectors.joining(" "));
    }

    /** 앞 {@code n}개 문장만 남긴다 — 절약 문장은 코드가 붙이는 경우 (#146). */
    public FeedbackClaims firstSentences(int n) {
        return new FeedbackClaims(sentences.subList(0, Math.min(n, sentences.size())));
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** LLM 응답(JSON 텍스트)을 읽는다. 형식이 맞지 않으면 빈 값. */
    public static Optional<FeedbackClaims> parse(String json) {
        if (json == null || json.isBlank()) return Optional.empty();
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode arr = root.path("sentences");
            if (!arr.isArray() || arr.isEmpty()) return Optional.empty();
            List<Sentence> sentences = new ArrayList<>();
            for (JsonNode s : arr) {
                String text = s.path("text").asText("");
                if (text.isBlank()) return Optional.empty();
                List<Claim> claims = new ArrayList<>();
                for (JsonNode c : s.path("claims")) {
                    claims.add(new Claim(
                            Type.valueOf(c.path("type").asText()),
                            c.path("subject").isTextual()
                                    ? Subject.valueOf(c.path("subject").asText())
                                    : null,
                            c.path("category").isTextual() ? c.path("category").asText() : null,
                            c.path("emotion").isTextual() ? c.path("emotion").asText() : null,
                            c.path("value").isNumber() ? c.path("value").asLong() : null,
                            c.path("weeks").isNumber() ? c.path("weeks").asInt() : null));
                }
                sentences.add(new Sentence(text, claims));
            }
            return Optional.of(new FeedbackClaims(sentences));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 구조화 출력 JSON 스키마 (Anthropic {@code output_config.format}). 모든 객체에 additionalProperties=false, 모든 필드 required. */
    public static Map<String, Object> schema() {
        Map<String, Object> claim = object(props(
                "type",
                Map.of("type", "string", "enum", names(Type.values())),
                "subject",
                nullable(Map.of("type", "string", "enum", names(Subject.values()))),
                "category",
                nullable(Map.of("type", "string")),
                "emotion",
                nullable(Map.of(
                        "type",
                        "string",
                        "enum",
                        List.of("NECESSARY", "SATISFIED", "IMPULSE", "STRESS_RELIEF", "REGRET"))),
                "value",
                nullable(Map.of("type", "integer")),
                "weeks",
                nullable(Map.of("type", "integer"))));
        Map<String, Object> sentence =
                object(props("text", Map.of("type", "string"), "claims", Map.of("type", "array", "items", claim)));
        return object(props("sentences", Map.of("type", "array", "items", sentence)));
    }

    /** 순서가 고정된 속성 맵 — 스키마가 매번 같아야 API의 스키마 캐시가 맞는다. */
    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static Map<String, Object> object(Map<String, Object> properties) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("type", "object");
        o.put("properties", properties);
        o.put("required", List.copyOf(properties.keySet()));
        o.put("additionalProperties", false);
        return o;
    }

    private static Map<String, Object> nullable(Map<String, Object> schema) {
        return Map.of("anyOf", List.of(schema, Map.of("type", "null")));
    }

    private static List<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }

    /** 시스템 프롬프트에 덧붙이는 주장 작성 규칙. */
    public static final String RULES =
            """

            [출력 형식 — 문장과 주장]
            문장마다 그 문장이 하는 주장을 claims에 함께 적는다. 시스템이 주장을 분석 재료와 대조하므로, 문장에 쓴 금액·'가장 크다'·'N주 연속'은 빠짐없이 주장으로 적는다.
            - AMOUNT: 문장에 쓴 금액 하나마다 하나. value는 그 금액(원 단위 정수, 반올림해 썼다면 반올림한 값). subject는 그 금액이 무엇의 금액인지:
              WEEK_TOTAL 이번 주 총 변동지출 / PREV_WEEK_TOTAL 지난주 총지출 / USUAL_WEEK 직전 4주 주당 평균 / WEEK_VS_USUAL 이번 주와 평소의 차이
              / MONTH_END_PREDICTED 예상 월말 총지출 / BUDGET 가용예산 / SAVINGS_GAP 저축 목표에서 멀어지는 금액(전체 월말 예상 초과)
              / CATEGORY_WEEK 그 카테고리의 이번 주 지출(category 필수) / CATEGORY_OVER 그 카테고리의 월말 예상 초과(category 필수)
              / TRANSACTION 거래 한 건의 금액(category 필수) / EMOTION_WEEK 이번 주 그 감정의 지출 합계(emotion 필수, 카테고리 안의 합계면 category도)
              / OTHER 위에 없는 재료의 금액
            - LARGEST: '가장 크다·가장 컸다'를 쓴 문장에 하나. subject는 LARGEST_TRANSACTION(이번 주 가장 큰 한 건) 또는 LARGEST_CATEGORY(이번 주 지출이 가장 큰 카테고리), category는 그 대상의 카테고리
            - STREAK: 'N주 연속'을 쓴 문장에 하나. category와 weeks
            쓰지 않는 필드는 null로 둔다. 문장 text에는 사용자에게 보일 문장만 쓴다.
            """;
}
