package com.planus.backend.domain.aifeedback.llm;

/** LLM 텍스트 생성. 기본 구현은 Anthropic Messages API. 다른 공급자는 이 인터페이스만 구현해 교체. */
public interface LlmClient {
    /**
     * 시스템·사용자 프롬프트로 텍스트를 생성한다.
     *
     * @param systemPrompt 시스템 프롬프트
     * @param userPrompt   사용자 프롬프트
     * @return 생성된 텍스트
     */
    String complete(String systemPrompt, String userPrompt);

    /**
     * JSON 스키마에 맞는 응답을 받는다 (#170). 응답 본문(JSON 텍스트)을 돌려준다. 지원하지 않는 구현은 예외를 던진다 — 호출부는 템플릿으로 넘어간다.
     *
     * @param schema JSON 스키마 (모든 객체 additionalProperties=false)
     */
    default String completeStructured(String systemPrompt, String userPrompt, java.util.Map<String, Object> schema) {
        throw new UnsupportedOperationException("구조화 출력 미지원");
    }

    /** 마지막 조회 이후의 호출 통계를 가져가고 0으로 되돌린다. 통계를 모으지 않는 구현은 빈 통계를 돌려준다. */
    default LlmCallGuard.Stats snapshotStats() {
        return new LlmCallGuard.Stats(0, 0, 0, 0, 0, 0);
    }
}
