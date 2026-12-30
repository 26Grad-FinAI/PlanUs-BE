package com.planus.backend.domain.aifeedback.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 생성 평가(#201)용 로컬 중계 서버. 운영 {@link AnthropicLlmClient}의 base-url을 이 서버로 돌려, 운영 코드를 바꾸지 않고 응답의 토큰 사용량과 HTTP
 * 호출 단위 지연을 기록한다.
 *
 * <p>호출 상한도 여기서 지킨다. 클라이언트 안의 재시도(429·5xx)까지 세므로 실제 과금되는 요청 수가 상한을 넘지 않는다. 자기 PC(루프백)에서만 받는다.
 */
final class LlmEvalProxy implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String upstream;
    private final int cap;

    private int requests;
    private int refused;
    private long inputTokens;
    private long outputTokens;
    private long cacheWriteTokens;
    private long cacheReadTokens;
    private final List<Long> millis = new ArrayList<>();

    LlmEvalProxy(String upstream, int cap) throws IOException {
        this.upstream = upstream;
        this.cap = cap;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    String baseUrl() {
        return url(server.getAddress().getAddress(), server.getAddress().getPort());
    }

    /** IPv6 주소는 대괄호로 감싸야 포트와 구분된다 — preferIPv6Addresses면 루프백이 ::1이 된다 (CodeRabbit). */
    static String url(InetAddress host, int port) {
        String h = host.getHostAddress();
        return "http://" + (host instanceof java.net.Inet6Address ? "[" + h + "]" : h) + ":" + port;
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            byte[] body = ex.getRequestBody().readAllBytes();
            if (!reserve()) {
                reply(ex, 400, "{\"error\":\"eval call cap\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(
                            URI.create(upstream + ex.getRequestURI().getPath()))
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            for (String h : List.of("x-api-key", "anthropic-version", "content-type")) {
                String v = ex.getRequestHeaders().getFirst(h);
                if (v != null) req.header(h, v);
            }
            long start = System.nanoTime();
            HttpResponse<byte[]> resp;
            try {
                resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (IOException e) {
                reply(ex, 502, "{\"error\":\"upstream\"}".getBytes(StandardCharsets.UTF_8));
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (resp.statusCode() == 200) record(resp.body(), (System.nanoTime() - start) / 1_000_000);
            reply(ex, resp.statusCode(), resp.body());
        }
    }

    private static void reply(HttpExchange ex, int status, byte[] body) throws IOException {
        ex.getResponseHeaders().add("content-type", "application/json");
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        ex.getResponseBody().write(body);
    }

    private synchronized boolean reserve() {
        if (requests >= cap) {
            refused++;
            return false;
        }
        requests++;
        return true;
    }

    private synchronized void record(byte[] body, long ms) throws IOException {
        JsonNode usage = MAPPER.readTree(body).path("usage");
        inputTokens += usage.path("input_tokens").asLong();
        outputTokens += usage.path("output_tokens").asLong();
        cacheWriteTokens += usage.path("cache_creation_input_tokens").asLong();
        cacheReadTokens += usage.path("cache_read_input_tokens").asLong();
        millis.add(ms);
    }

    /** 렌더 하나가 쓸 수 있는 최대 시도(3회)만큼 상한이 남아 있는지. */
    synchronized boolean roomForRender() {
        return requests + 3 <= cap;
    }

    synchronized int requests() {
        return requests;
    }

    synchronized int refused() {
        return refused;
    }

    synchronized long cacheWriteTokens() {
        return cacheWriteTokens;
    }

    synchronized long cacheReadTokens() {
        return cacheReadTokens;
    }

    synchronized long inputTokens() {
        return inputTokens;
    }

    synchronized long outputTokens() {
        return outputTokens;
    }

    synchronized List<Long> sortedMillis() {
        return millis.stream().sorted().toList();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
