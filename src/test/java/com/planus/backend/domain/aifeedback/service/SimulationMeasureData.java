package com.planus.backend.domain.aifeedback.service;

import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import javax.sql.DataSource;

/** 개발 DB에서 내보낸 한 사용자의 CSV를 로컬 테스트 DB에 넣는다 (#127 측정용, 개인 데이터는 저장소 밖 폴더에 둔다). */
final class SimulationMeasureData {

    static final long USER_ID = 4L;

    private SimulationMeasureData() {}

    static void load(DataSource dataSource, Path dir) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            try (var st = c.createStatement()) {
                st.execute("SET session_replication_role = replica"); // 내보낸 한 사용자분만 넣으므로 FK 검사 생략
            }
            copyIn(c, "user", dir.resolve("user.csv"));
            copyIn(c, "user_profile", dir.resolve("user_profile.csv"));
            copyIn(c, "budget", dir.resolve("budget.csv"));
            copyIn(c, "budget_category", dir.resolve("budget_category.csv"));
            copyIn(c, "expense", dir.resolve("expense.csv"));
            try (var st = c.createStatement()) {
                st.execute("SET session_replication_role = DEFAULT");
            }
        }
    }

    private static void copyIn(Connection c, String table, Path csv) throws Exception {
        String header;
        try (var r = new java.io.BufferedReader(new FileReader(csv.toFile(), StandardCharsets.UTF_8))) {
            header = r.readLine();
        }
        if (header.startsWith("﻿")) header = header.substring(1);
        String cols = String.join(
                ",",
                java.util.Arrays.stream(header.split(","))
                        .map(s -> "\"" + s.trim() + "\"")
                        .toList());
        try (var r = new FileReader(csv.toFile(), StandardCharsets.UTF_8)) {
            // 드라이버가 runtimeOnly라 리플렉션으로 CopyManager를 쓴다
            Object pg = c.unwrap(Class.forName("org.postgresql.PGConnection"));
            Object copy = pg.getClass().getMethod("getCopyAPI").invoke(pg);
            copy.getClass()
                    .getMethod("copyIn", String.class, java.io.Reader.class)
                    .invoke(copy, "COPY \"" + table + "\" (" + cols + ") FROM STDIN WITH (FORMAT csv, HEADER true)", r);
        }
    }
}
