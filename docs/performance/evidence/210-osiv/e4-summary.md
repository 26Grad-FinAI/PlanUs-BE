# E4 (python loadtest/analysis/fault.py)
| 실행 | 무관 p99(ms) | 요청실패% | SLO | Tomcat최대 | Tomcat200 첫 도달(s) | Hikari active최대 | Hikari pending최대 | 장애호출 p50(ms) | 장애호출 p95(ms) | stub max_inflight | 서버 응답(장애 구간) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| ab-osiv-cur-burst-off-1 | 14 | 0.0 | 통과 | 33 | - | 10 | 24 | 14 | 24 | 5 | 200:4931 |
| ab-osiv-cur-mail-off-1 | 10 | 0.0 | 통과 | 3 | - | 3 | 0 | 6 | 10 | 96 | 200:490 |
| ab-osiv-cur-burst-off-2 | 17 | 0.0 | 통과 | 46 | - | 9 | 32 | 14 | 26 | 5 | 200:4892 |
| ab-osiv-cur-mail-off-2 | 11 | 0.0 | 통과 | 5 | - | 5 | 0 | 6 | 11 | 96 | 200:489 |

ab-osiv-cur-burst-off-1: 덤프 5회, (Hikari 대기, 그 중 markFailed) = [(0, 0), (0, 0), (0, 0), (0, 0), (0, 0)], 커넥션 타임아웃 로그 0건
ab-osiv-cur-burst-off-2: 덤프 5회, (Hikari 대기, 그 중 markFailed) = [(0, 0), (0, 0), (0, 0), (0, 0), (0, 0)], 커넥션 타임아웃 로그 0건
