package com.planus.backend.domain.aifeedback.service;

import com.planus.backend.TestcontainersConfig;
import java.nio.file.Path;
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

    private static final long USER_ID = SimulationMeasureData.USER_ID;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private AiFeedbackService service;

    @Test
    @DisplayName("[측정] 절약 시뮬레이션 재계산 응답 시간 — 실제 PostgreSQL, 한 사용자의 약 10개월치")
    void recalcLatency() throws Exception {
        String dir = System.getenv("SIM_LATENCY_DIR");
        Assumptions.assumeTrue(dir != null, "SIM_LATENCY_DIR 미설정 → 스킵");
        SimulationMeasureData.load(dataSource, Path.of(dir));

        LocalDate first = LocalDate.of(2026, 3, 1);
        LocalDate last = LocalDate.of(2026, 11, 25);
        // 워밍업: JIT·커넥션·쿼리 계획 캐시
        for (int i = 0; i < 20; i++) service.computeActionsAsOf(USER_ID, last);

        List<Long> withMicros = new ArrayList<>();
        List<Long> withoutMicros = new ArrayList<>();
        for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
            long t0 = System.nanoTime();
            var r = service.computeActionsAsOf(USER_ID, day);
            long us = (System.nanoTime() - t0) / 1_000;
            (r.actions().isEmpty() ? withoutMicros : withMicros).add(us);
        }
        report("액션 있는 날(전체 계산)", withMicros);
        report("액션 없는 날(일찍 끝남)", withoutMicros);
        List<Long> all = new ArrayList<>(withMicros);
        all.addAll(withoutMicros);
        report("전체", all);
    }

    private static void report(String label, List<Long> micros) {
        if (micros.isEmpty()) return;
        List<Long> v = new ArrayList<>(micros);
        Collections.sort(v);
        int n = v.size();
        System.out.printf(
                "[#127 재계산 지연] %s %d일 | p50 %.1fms p95 %.1fms p99 %.1fms 최대 %.1fms | 평균 %.1fms%n",
                label,
                n,
                v.get(n / 2) / 1000.0,
                v.get((int) (n * 0.95)) / 1000.0,
                v.get((int) (n * 0.99)) / 1000.0,
                v.get(n - 1) / 1000.0,
                v.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0);
    }
}
