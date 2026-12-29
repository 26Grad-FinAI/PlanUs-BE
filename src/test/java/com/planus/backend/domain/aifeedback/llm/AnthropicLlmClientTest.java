package com.planus.backend.domain.aifeedback.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 요청 본문의 프롬프트 캐싱 지점 (#189). 가짜 서버라 비용이 들지 않는다. */
class AnthropicLlmClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private final List<JsonNode> requests = new ArrayList<>();
    private AnthropicLlmClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/messages", ex -> {
            synchronized (requests) {
                requests.add(MAPPER.readTree(ex.getRequestBody()));
            }
            byte[] body = "{\"content\":[{\"type\":\"text\",\"text\":\"안녕\"}],\"usage\":{\"input_tokens\":1}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        client = new AnthropicLlmClient();
        ReflectionTestUtils.setField(client, "apiKey", "test-key");
        ReflectionTestUtils.setField(client, "model", "m");
        ReflectionTestUtils.setField(client, "maxTokens", 10);
        ReflectionTestUtils.setField(
                client, "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("앞부분 끝에만 캐시 지점을 두고, 뒷부분은 그 뒤 블록으로 보낸다")
    void marksOnlyStablePart() {
        assertThat(client.complete("고정 규칙", "\n- 월초 톤", "재료")).isEqualTo("안녕");

        JsonNode system = requests.get(0).path("system");
        assertThat(system.isArray()).isTrue();
        assertThat(system).hasSize(2);
        assertThat(system.get(0).path("text").asText()).isEqualTo("고정 규칙");
        assertThat(system.get(0).path("cache_control").path("type").asText()).isEqualTo("ephemeral");
        assertThat(system.get(1).path("text").asText()).isEqualTo("\n- 월초 톤");
        assertThat(system.get(1).has("cache_control")).isFalse();
        assertThat(requests.get(0).path("messages").get(0).path("content").asText())
                .isEqualTo("재료");
    }

    @Test
    @DisplayName("뒷부분이 비면 블록 하나만 보낸다 (빈 텍스트 블록은 API가 거절한다)")
    void omitsEmptyVariablePart() {
        client.complete("월말 규칙", "", "재료");

        JsonNode system = requests.get(0).path("system");
        assertThat(system).hasSize(1);
        assertThat(system.get(0).path("cache_control").path("type").asText()).isEqualTo("ephemeral");
    }

    @Test
    @DisplayName("두 인자 호출은 이전처럼 시스템 프롬프트를 문자열로 보내고 캐시 지점이 없다")
    void plainCallIsUnchanged() {
        client.complete("규칙", "재료");

        JsonNode system = requests.get(0).path("system");
        assertThat(system.isTextual()).isTrue();
        assertThat(system.asText()).isEqualTo("규칙");
    }
}
