# 부하 테스트 재현 환경 (#186)

앱·PostgreSQL·Prometheus·Grafana를 Docker로 띄우고 k6로 부하를 준다. DEV 서버·공유 DB에는 영향이 없다.
측정 결과와 해석은 [`docs/performance/baseline.md`](../docs/performance/baseline.md).

## 준비물

- Docker. k6는 따로 설치하지 않는다(`grafana/k6` 컨테이너로 실행, T23). `smoke`처럼 손으로 돌릴 때만 호스트에 있으면 편하다
- Windows: `%UserProfile%\.wslconfig`에 `memory=16GB`, `swap=4GB`. 임시 포트 설정은 바꿀 필요 없다
- 디스크 약 3GB (합성 데이터 약 420만 행)

## 실행

```bash
# 1) 앱 빌드 후 환경 기동 (앱 2 vCPU·1GiB, DB 2 vCPU·1GiB 로 제한)
./gradlew bootJar
docker compose -f loadtest/docker-compose.yml up -d --build

# 2) 앱이 Flyway 마이그레이션을 끝내면(health 200) 합성 데이터 → 정리 → 템플릿. 한 번만, 약 3분
curl -s 127.0.0.1:18080/actuator/health
docker compose -f loadtest/docker-compose.yml exec -T db   psql -U planus -d planus -v users=5000 -v months=12 -v asof=2026-12-06 < loadtest/seed/seed.sql
bash loadtest/seed/make-template.sh        # VACUUM (ANALYZE) → CHECKPOINT → planus_template

# 3) 측정 — 표준 절차(DB 복원 → 재시작 → CHECKPOINT → 예열 3분 → 통계 초기화 → 측정 → 기록)
bash loadtest/run.sh stress base-stress-1                       # 한계점 찾기 약 15분 (+준비 약 4분)
bash loadtest/run.sh spike  base-spike-1                        # 월말 알림 직후 급증 약 3.5분
bash loadtest/run.sh spike  devmem-spike-1 loadtest/docker-compose.dev-memory.yml   # DEV 메모리 조건
bash loadtest/batch-baseline.sh                                 # 기준선 10회 (약 2시간 50분)
bash loadtest/batch-fixed.sh 80                                 # 단계형 판정 R 뒤: R·R+10 고정 도착률 (약 1시간 20분)
#    결과: loadtest/results/<실행 이름>/ (k6 요약, 컨테이너 CPU·메모리·스왑, 쿼리 통계, 앱 상태)

# 4) 분석 — 사용자·서버·컨테이너 지표를 구간별로
python loadtest/analysis/stages.py stress     loadtest/results/base-stress-1
python loadtest/analysis/stages.py spike      loadtest/results/base-spike-1
python loadtest/analysis/stages.py bottleneck loadtest/results/base-stress-1
python loadtest/analysis/stages.py judge      loadtest/results/base-stress-{1,2,3} loadtest/results/base-spike-{1,2,3}

# 5) 정리
docker compose -f loadtest/docker-compose.yml down       # 데이터 유지
docker compose -f loadtest/docker-compose.yml down -v    # 데이터까지 삭제
```

규칙:
- **전원 연결, 노트북 덮개 열림, Windows 전원 모드 '최고 성능'**에서 잰다. 배터리면 `run.sh`가 시작하지 않고, 측정 중 절전·전원 분리·버린 반복이 있으면 `validity.txt`가 INVALID다(T18).
- 개선 전후 비교는 **같은 절차로 3회 이상** 돌려 범위로 보고한다. 이 PC는 하이브리드 CPU라 실행마다 흔들린다.
- k6 요약의 `버린 반복`이 0이 아니면 그 실행은 의도한 부하를 주지 못한 것이다(`dropped_iterations` 임계값 FAIL).
- 클라이언트 타임아웃은 10초(`-e TIMEOUT=`). 요청이 실패하면 세션을 그만둔다.

## 보는 곳

| 도구 | 주소 | 용도 |
|---|---|---|
| Grafana | http://localhost:3000 → PlanUs › PlanUs 부하 테스트 | 사용자(k6) p95·p99·실패, URI별 서버 p95·p99, HikariCP, Tomcat 스레드, CPU, 힙, GC |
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
| `../src/main/resources/application-loadtest.yaml` | 지표 노출, 배치 cron 끄기. 관리 포트 분리, 응답마다 연결 종료. 그 밖의 설정은 운영과 같다 |
| `seed/seed.sql` | 합성 사용자·지출·수입·예산. 난수 시드와 기준일(`asof`) 고정 |
| `seed/make-template.sh` | 정리(VACUUM·CHECKPOINT) 후 템플릿 DB 생성 |
| `run.sh` | 표준 실행 절차 |
| `docker-compose.dev-memory.yml` | DEV EC2 메모리 조건(앱 526MiB + 스왑 2GiB, `MaxRAM=903m`) |
| `k6/planus.js` | 사용자 세션 시나리오와 부하 프로필. 5,000명 전원 토큰을 테스트 키로 직접 서명 |
| `grafana/` | 데이터 소스·대시보드 자동 등록 |
| `analysis/stages.py` | 구간별 지표와 0-4 판정(단계 SLO, 첫 병목, 회복 시간, 여러 실행 집계) |
| `batch-baseline.sh` | v2 기준선 배치(종류를 섞은 순서, 실행 사이 3분 휴식) |
| `analysis/sample.sh` | 앱·DB 컨테이너 CPU·메모리·스왑 기록 |
| `analysis/sample-k6.ps1` | k6 컨테이너 CPU·메모리, PC·WSL2 VM 상태 기록 (부하 발생기 병목 확인) |
| `batch-ab.sh` | 개선 전후를 번갈아 재는 배치(#189). 이미지는 `APP_IMAGE`, 템플릿은 `TEMPLATE`로 고른다 |
| `analysis/ab.py` | `ab-base-*`·`ab-idx-*` 쌍을 나란히 비교(단계별 SLO, 회복 시간, 첫 병목, budget 쿼리 비중, PC CPU 성능) |
| `batch-fixed.sh` | 고정 도착률 배치. 2/3 통과면 `ROUNDS="4 5"`로 더 잰다 |
| `analysis/env-check.sh` | 측정 전 환경 검사(WSL2 메모리, 재시작 대기, 지표 수집 등) |
| `analysis/power.ps1` | 전원 상태 확인(시작 전), 절전·전원 분리 검사(끝난 뒤) |
| `analysis/stages_v1.py`, `analysis/timeline.py` | v1 결과 재추출용 |

## 주의

- 절대 수치는 실서버와 다르다(같은 PC의 DB, nginx·TLS 없음, CPU 크레딧 없음). **같은 환경에서 개선 전후를 비교**하는 용도다.
- k6도 같은 PC(같은 WSL2 VM)에서 돈다. 앱·DB를 2코어씩 제한하고 나머지 코어를 k6가 쓴다.
- 부하 테스트 프로필은 **응답마다 연결을 닫는다**(DEV의 nginx→앱과 같게, T21).
- `/actuator/prometheus`는 `loadtest` 프로필에서만 열린다.
