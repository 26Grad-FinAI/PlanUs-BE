package com.planus.backend.domain.aibudget.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.planus.backend.domain.aibudget.client.dto.AiBudgetRequest;
import com.planus.backend.domain.aibudget.config.AiBudgetProperties;
import com.planus.backend.global.apiPayload.code.GeneralErrorCode;
import com.planus.backend.global.apiPayload.exception.GeneralException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** health check 는 짧은 타임아웃, 예산 산출은 긴 타임아웃을 따로 쓰는지 확인한다 (#188). */
class AiBudgetClientTimeoutTest {

    private HttpServer server;
    private AiBudgetClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        // 두 경로 모두 2초 뒤에 응답한다
        server.createContext("/health", ex -> respondAfter(ex, 2000, "ok"));
        server.createContext("/v1/plan", ex -> respondAfter(ex, 2000, "{}"));
        server.start();

        AiBudgetProperties props = new AiBudgetProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setConnectTimeout(1);
        props.setReadTimeout(5);
        props.setHealthReadTimeout(1);
        client = new AiBudgetClient(props);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static void respondAfter(com.sun.net.httpserver.HttpExchange ex, long millis, String body)
            throws java.io.IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
        } catch (java.io.IOException ignored) {
            // 클라이언트가 먼저 끊은 경우
        } finally {
            ex.close();
        }
    }

    @Test
    @DisplayName("health 응답이 health 타임아웃보다 늦으면 오래 기다리지 않고 503 예외로 끝난다")
    void healthCheck_slowServer_failsFastWith503() {
        long start = System.nanoTime();

        assertThatThrownBy(() -> client.healthCheck())
                .isInstanceOf(GeneralException.class)
                .extracting(e -> ((GeneralException) e).getErrorCode())
                .isEqualTo(GeneralErrorCode.AI_BUDGET_SERVICE_UNAVAILABLE);

        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertThat(elapsedMs).as("health 타임아웃(1초) 근처에서 끝나야 한다").isLessThan(1900);
    }

    @Test
    @DisplayName("예산 산출 요청은 health 타임아웃의 영향을 받지 않는다")
    void requestPlan_usesLongReadTimeout() {
        AiBudgetRequest request = new AiBudgetRequest("1", java.util.Map.of(), "", java.util.List.of());

        assertThat(client.requestPlan(request)).isNotNull();
    }
}
