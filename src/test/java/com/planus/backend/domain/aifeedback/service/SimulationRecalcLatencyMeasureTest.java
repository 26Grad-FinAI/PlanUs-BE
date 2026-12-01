package com.planus.backend.domain.aifeedback.service;

import com.planus.backend.TestcontainersConfig;
import java.io.FileReader;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * 절약 시뮬레이션 재계산({@link AiFeedbackService#computeActionsAsOf}) 응답 시간을 실제 PostgreSQL(Testcontainers)에서 잰다 (#127).
 * 개발 DB에서 내보낸 한 사용자의 데이터 파일이 있을 때만 돈다. 환경변수 SIM_LATENCY_DIR = CSV 폴더(저장소 밖).
 * 거래 내용은 출력하지 않고 건수와 시간만 낸다.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ActiveProfiles("test")
class SimulationRecalcLatencyMeasureTest {

    private static final long USER_ID = 4L;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private AiFeedbackService service;

    private void copyIn(Connection c, String table, Path csv) throws Exception {
        String header;
        try (var r = new java.io.BufferedReader(new FileReader(csv.toFile(), java.nio.charset.StandardCharsets.UTF_8))) {
            header = r.readLine();
        }
        if (header.startsWith("﻿")) header = header.substring(1);
        String cols = String.join(",", java.util.Arrays.stream(header.split(","))
                .map(s -> "\"" + s.trim() + "\"")
                .toList());
        try (var r = new FileReader(csv.toFile(), java.nio.charset.StandardCharsets.UTF_8)) {
            // 드라이버가 runtimeOnly라 리플렉션으로 CopyManager를 쓴다
            Object pg = c.unwrap(Class.forName("org.postgresql.PGConnection"));
            Object copy = pg.getClass().getMethod("getCopyAPI").invoke(pg);
            copy.getClass()
                    .getMethod("copyIn", String.class, java.io.Reader.class)
                    .invoke(copy, "COPY \"" + table + "\" (" + cols + ") FROM STDIN WITH (FORMAT csv, HEADER true)", r);
        }
    }

    @Test
    @DisplayName("[측정] 절약 시뮬레이션 재계산 응답 시간 — 실제 PostgreSQL, 한 사용자의 약 10개월치")
    void recalcLatency() throws Exception {
        String dir = System.getenv("SIM_LATENCY_DIR");
        Assumptions.assumeTrue(dir != null, "SIM_LATENCY_DIR 미설정 → 스킵");
        Path d = Path.of(dir);

        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            try (var st = c.createStatement()) {
                st.execute("SET session_replication_role = replica"); // 내보낸 한 사용자분만 넣으므로 FK 검사 생략
            }
            copyIn(c, "user", d.resolve("user.csv"));
            copyIn(c, "user_profile", d.resolve("user_profile.csv"));
            copyIn(c, "budget", d.resolve("budget.csv"));
            copyIn(c, "budget_category", d.resolve("budget_category.csv"));
            copyIn(c, "expense", d.resolve("expense.csv"));
            try (var st = c.createStatement()) {
                st.execute("SET session_replication_role = DEFAULT");
            }
        }

        LocalDate first = LocalDate.of(2026, 3, 1);
        LocalDate last = LocalDate.of(2026, 11, 25);
        // 워밍업: JIT·커넥션·쿼리 계획 캐시
        for (int i = 0; i < 20; i++) service.computeActionsAsOf(USER_ID, last);

        List<Long> micros = new ArrayList<>();
        int withActions = 0;
        for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
            long t0 = System.nanoTime();
            var r = service.computeActionsAsOf(USER_ID, day);
            micros.add((System.nanoTime() - t0) / 1_000);
            if (!r.actions().isEmpty()) withActions++;
        }
        Collections.sort(micros);
        int n = micros.size();
        System.out.printf(
                "[#127 재계산 지연] 날짜 %d일 (액션 있음 %d일) | p50 %.1fms p95 %.1fms p99 %.1fms 최대 %.1fms | 평균 %.1fms%n",
                n,
                withActions,
                micros.get(n / 2) / 1000.0,
                micros.get((int) (n * 0.95)) / 1000.0,
                micros.get((int) (n * 0.99)) / 1000.0,
                micros.get(n - 1) / 1000.0,
                micros.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0);
    }
}
