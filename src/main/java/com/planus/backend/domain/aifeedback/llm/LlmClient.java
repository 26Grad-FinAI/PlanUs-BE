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
     * 시스템 프롬프트를 바뀌지 않는 앞부분과 요청마다 달라지는 뒷부분으로 나눠 생성한다. 프롬프트 캐싱을 지원하는 구현은 앞부분까지를 캐시한다 (#189).
     *
     * <p>모델이 받는 시스템 프롬프트는 {@code stableSystem + variableSystem}이다. 기본 구현은 둘을 이어 {@link #complete(String, String)}을
     * 부른다. 다른 클라이언트를 감싸는 구현(계측 데코레이터 등)은 이 메서드도 넘겨줘야 한다. 넘기지 않으면 캐싱 없이 호출된다.
     *
     * @param stableSystem   요청 사이에 글자 하나 바뀌지 않는 시스템 프롬프트 앞부분
     * @param variableSystem 요청마다 달라질 수 있는 뒷부분 (비어 있어도 된다)
     */
    default String complete(String stableSystem, String variableSystem, String userPrompt) {
        return complete(stableSystem + variableSystem, userPrompt);
    }

    /** 마지막 조회 이후의 호출 통계를 가져가고 0으로 되돌린다. 통계를 모으지 않는 구현은 빈 통계를 돌려준다. */
    default LlmCallGuard.Stats snapshotStats() {
        return new LlmCallGuard.Stats(0, 0, 0, 0, 0, 0);
    }
}
