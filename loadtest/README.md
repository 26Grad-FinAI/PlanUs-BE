# 부하 테스트 재현 환경 (#186)

앱·PostgreSQL·Prometheus·Grafana를 Docker로 띄우고 k6로 부하를 준다. DEV 서버·공유 DB에는 영향이 없다.
측정 결과와 해석은 [`docs/performance/baseline.md`](../docs/performance/baseline.md).

## 준비물

- Docker, [k6](https://grafana.com/docs/k6/latest/set-up/install-k6/) v1 이상
- 디스크 약 3GB (합성 데이터 약 420만 행)

## 실행

```bash
# 1) 앱 빌드 후 환경 기동 (앱 2 vCPU·1GB, DB 2 vCPU·1GB 로 제한)
./gradlew bootJar
docker compose -f loadtest/docker-compose.yml up -d --build
#    자원 제한 바꾸기: APP_CPUS=2 APP_MEM=2g DB_CPUS=2 DB_MEM=1g docker compose ... up -d

# 2) 앱이 Flyway 마이그레이션을 끝내면(health 200) 합성 데이터 넣기 — 약 2분
curl -s localhost:18080/actuator/health
docker compose -f loadtest/docker-compose.yml exec -T db \
  psql -U planus -d planus -v users=5000 -v months=12 < loadtest/seed/seed.sql

# 3) 부하
mkdir -p loadtest/results
k6 run -e PROFILE=smoke  loadtest/k6/planus.js            # 스크립트 확인 30초
k6 run -e PROFILE=stress loadtest/k6/planus.js            # 한계점 찾기 약 18분
k6 run -e PROFILE=spike -e RATE=20 loadtest/k6/planus.js  # 월말 알림 직후 급증 약 3.5분
k6 run -e PROFILE=load  -e RATE=30 loadtest/k6/planus.js  # 일정 부하 5분

# 4) 정리
docker compose -f loadtest/docker-compose.yml down       # 데이터 유지
docker compose -f loadtest/docker-compose.yml down -v    # 데이터까지 삭제
```

## 보는 곳

| 도구 | 주소 | 용도 |
|---|---|---|
| Grafana | http://localhost:3000 → PlanUs › PlanUs 부하 테스트 | URI별 처리량·p95·p99, HikariCP, Tomcat 스레드, CPU, 힙, GC |
| Prometheus | http://localhost:9090 | 지표 직접 질의 |
| pg_stat_statements | `docker compose -f loadtest/docker-compose.yml exec db psql -U planus -d planus` | 쿼리별 호출 수·누적 시간 |

느린 쿼리 찾기 (측정 전에 `SELECT pg_stat_statements_reset();`):

```sql
SELECT calls, round(total_exec_time) AS total_ms, round(mean_exec_time::numeric, 2) AS mean_ms,
       round((100 * total_exec_time / sum(total_exec_time) OVER ())::numeric, 1) AS pct, left(query, 120)
FROM pg_stat_statements ORDER BY total_exec_time DESC LIMIT 10;
```

## 구성

| 파일 | 내용 |
|---|---|
| `docker-compose.yml` | 앱(운영 Dockerfile 그대로)·DB(pg_stat_statements)·Prometheus·Grafana |
| `../src/main/resources/application-loadtest.yaml` | 지표 노출, 배치 cron 끄기. 그 밖의 설정은 운영과 같다 |
| `seed/seed.sql` | 합성 사용자·지출·수입·예산. 난수 시드 고정 |
| `k6/planus.js` | 사용자 세션 시나리오와 부하 프로필 |
| `grafana/` | 데이터 소스·대시보드 자동 등록 |
| `analysis/stages.py` | stress 단계별 지표 추출 (`python loadtest/analysis/stages.py <시작> <끝> 10,20,40,60,80,100,120`) |
| `analysis/timeline.py` | 15초 간격 타임라인 추출 (spike 분석) |

## 주의

- 절대 수치는 실서버와 다르다(같은 PC의 DB, nginx·TLS 없음, CPU 크레딧 없음). **같은 환경에서 개선 전후를 비교**하는 용도다.
- k6도 같은 PC에서 돈다. 앱·DB를 2코어씩 제한하고 나머지 코어를 k6가 쓴다.
- `/actuator/prometheus`는 `loadtest` 프로필에서만 열린다.
