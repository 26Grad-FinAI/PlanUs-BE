## stress — 단계별 SLO 통과 (쌍마다 base | idx)

| 단계 | base-1 | idx-1 | base-2 | idx-2 | base-3 | idx-3 |
|---|---|---|---|---|---|---|
| 20 | ○ 11.8ms | ○ 7.1ms | ○ 12.6ms | ○ 7.3ms | ○ 12.2ms | ○ 7.0ms |
| 40 | ○ 12.6ms | ○ 6.9ms | ○ 12.8ms | ○ 7.4ms | ○ 12.7ms | ○ 7.0ms |
| 60 | ○ 15.2ms | ○ 8.5ms | ○ 16.1ms | ○ 8.7ms | ○ 15.3ms | ○ 8.4ms |
| 80 | ○ 17.2ms | ○ 9.4ms | ○ 19.4ms | ○ 9.5ms | ○ 17.3ms | ○ 9.4ms |
| 100 | ○ 101ms | ○ 6.9ms | × 1648ms | ○ 6.8ms | ○ 108ms | ○ 6.7ms |
| 120 | × 9451ms | ○ 149ms | × 3536ms | ○ 384ms | × 9641ms | ○ 201ms |

| 쌍 | 순서 | base 유효 | idx 유효 | base PC CPU성능% | idx PC CPU성능% | base budget 비중%/ms | idx budget 비중%/ms |
|---|---|---|---|---|---|---|---|
| 1 | base→idx | VALID | VALID | 136 | 146 | 89.4 / 7.8 | 3.6 / 0.0 |
| 2 | idx→base | VALID | VALID | 133 | 146 | 89.9 / 9.9 | 3.6 / 0.0 |
| 3 | base→idx | VALID | VALID | 134 | 146 | 89.5 / 8.0 | 3.6 / 0.0 |

### base — 0-4 판정 (stages.py judge)

## stress 단계별 SLO (3회)

| 단계 | ab-base-stress-1 | ab-base-stress-2 | ab-base-stress-3 | 판정 |
|---|---|---|---|---|
| 20 | ○ | ○ | ○ | 통과 (3/3) |
| 40 | ○ | ○ | ○ | 통과 (3/3) |
| 60 | ○ | ○ | ○ | 통과 (3/3) |
| 80 | ○ | ○ | ○ | 통과 (3/3) |
| 100 | ○ | × | ○ | 보류: 같은 배치 조건으로 2회 더 (2/3) |
| 120 | × | × | × | 불통과 (0/3) |

최대 처리 가능 부하(단계형): 80세션/s — 보류 단계 [100]가 있어 확정 전

첫 병목(실행별): ab-base-stress-1: Hikari / ab-base-stress-2: Hikari / ab-base-stress-3: Hikari
첫 병목(판정, 같은 결과 2회 이상): Hikari

### idx — 0-4 판정 (stages.py judge)

## stress 단계별 SLO (3회)

| 단계 | ab-idx-stress-1 | ab-idx-stress-2 | ab-idx-stress-3 | 판정 |
|---|---|---|---|---|
| 20 | ○ | ○ | ○ | 통과 (3/3) |
| 40 | ○ | ○ | ○ | 통과 (3/3) |
| 60 | ○ | ○ | ○ | 통과 (3/3) |
| 80 | ○ | ○ | ○ | 통과 (3/3) |
| 100 | ○ | ○ | ○ | 통과 (3/3) |
| 120 | ○ | ○ | ○ | 통과 (3/3) |

최대 처리 가능 부하(단계형): 120세션/s 이상 — 최고 단계까지 통과. 0-4 상한 규칙대로 STRESS_MAX 를 늘려 다시 잰다

첫 병목(실행별): ab-idx-stress-1: Hikari / ab-idx-stress-2: Hikari / ab-idx-stress-3: Hikari · 앱 CPU (동시)
첫 병목(판정, 같은 결과 2회 이상): Hikari

## spike — 급증(초당 5→200→5세션) 쌍별 비교

| 실행 | 순서 | 유효 | PC CPU성능% | 급증 중 시작 세션 포기% | 급증 요청실패% | 급증 성공 p95 ms | 회복 시간 | 첫 병목 | budget 비중% |
|---|---|---|---|---|---|---|---|---|---|
| base-1 | idx→base | VALID | 195 | 93.1 | 70.7 | 8283 | 80초 | Hikari | 86.7 |
| idx-1 | idx→base | VALID | 202 | 83.9 | 57.6 | 7753 | 70초 | Hikari | 2.9 |
| base-2 | base→idx | VALID | 187 | 90.9 | 67.6 | 8565 | 80초 | Hikari | 87.4 |
| idx-2 | base→idx | VALID | 194 | 85.7 | 59.2 | 8323 | 70초 | Hikari | 2.7 |
| base-3 | idx→base | VALID | 197 | 90.3 | 65.4 | 8489 | 80초 | Hikari | 87.9 |
| idx-3 | idx→base | VALID | 196 | 85.3 | 58.4 | 7451 | 75초 | Hikari | 2.8 |

- base 회복 시간 중앙값 80초, 범위 80~80초 (회복 못 하면 꼬리 길이+1로 셈)

- idx 회복 시간 중앙값 70초, 범위 70~75초 (회복 못 하면 꼬리 길이+1로 셈)

※ 무효(INVALID) 실행은 판정에서 빼고 다시 잰 뒤 쓴다(0-4). 위 표에 INVALID 가 있으면 이 비교는 확정이 아니다.
