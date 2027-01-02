# 💸 PlanUs
### 이번 달 예산, 이제 감으로 정하지 마세요
### 공공데이터 기반 예산 제안 · AI 소비 분석 및 피드백 · 또래 비교 서비스
<img width="1920" height="890" alt="planus-thumbnail" src="https://github.com/user-attachments/assets/e6670373-cba3-494b-a544-779070286e90" />


---

## 📌 Project Overview
PlanUs는 사용자가 예산을 직접 계산하고 지출을 혼자 점검하는 대신,
**프로필(소득·고정지출·저축 목표)로 AI가 카테고리별 월 예산을 산출**하고
**매주·매월 지출을 분석해 LLM이 사실에 맞는 피드백 문장을 써 주며**
**절약 제안을 시뮬레이션해 바로 예산에 반영할 수 있게 하는** 가계부 서비스입니다.

지출 기록부터 예산 산출, 소비 분석, 피드백, 절약 실행까지
돈 관리의 한 주기를 하나로 연결했습니다.

---

## 🎯 Problem & Solution

### ❗ Problem
- **예산 짜기가 어렵다** — 소득·고정지출·저축 목표를 보고 카테고리별 예산을 나누는 일을 사용자가 직접 해야 해요
- **기록만 하고 끝난다** — 지출을 적어도 이번 달이 괜찮은지, 무엇 때문에 넘는지 스스로 해석하기 어려워요
- **AI 조언을 믿기 어렵다** — LLM은 그럴듯하지만 틀린 숫자, 재료에 없는 원인을 지어낼 수 있어요
- **절약이 행동으로 이어지지 않는다** — "식비를 줄이세요"만으로는 얼마나, 어떻게 줄일지 알 수 없어요

### ✅ Solution
- **AI 예산 산출** — 프로필 완료 시와 매월 1일, AI 예산 서버가 카테고리별 예산을 산출해요
- **분석은 코드, 문장은 LLM** — 이상치·월말 예측·초과 원인·절약 액션은 코드로 계산하고, LLM은 그 재료로 문장만 써요
- **문장 검사기** — LLM 응답의 숫자·기간·대상·톤을 재료와 대조해 틀리면 재시도하고, 끝까지 틀리면 템플릿으로 대체해요
- **절약 시뮬레이션** — 피드백의 절약 제안을 오늘 기준으로 다시 계산해 효과를 보여 주고, 원하면 예산에 반영해요

---

## 🧰 Key Features
- 🤖 **AI 예산 산출** (프로필 저장·매월 1일 자동 산출, 요청 상태 PENDING → IN_PROGRESS → COMPLETED 관리, 완료 시 FCM 푸시)
- 📝 **주간·월말 AI 피드백** (매주 월요일·매월 1일 배치 생성, 사용자 반응 수집 → 다음 피드백 개인화)
- 💡 **절약 시뮬레이션** (절약 제안 조회 → 효과 시뮬레이션 → 예산 반영, 같은 피드백의 제안은 한 번만 반영)
- 📊 **소비 통계·또래 비교·월간 리포트**
- 🏠 **홈 화면** (요약·달력·일별·최근 내역)
- 💳 **지출·수입 기록** (반복 지출 자동 등록)
- 🔐 **카카오·구글 로그인, 이메일 가입** (JWT, 비밀번호 재설정 메일 인증)

---

## 🚀 Technical Highlights

- 🧮 **"분석은 코드, 문장은 LLM" 피드백 파이프라인**
  - 주간 피드백을 10단계로 나눠 계산과 생성을 분리
    - **[0~1] 데이터 로드** → **[1.5] 활동성 가드**(기록이 적으면 분석 생략) → **[2] 페이싱 비교** → **[3] 이상치 탐지**
    - **[4] 월말 예측·저축 진단** → **[5] 초과 카테고리·원인 신호** → **[6] 피드백 유형 결정** → **[7] 절약 액션 산출** → **[8] 재료 조립** → **[9] LLM 렌더링**
  - 이상치 탐지는 **robust modified z-score + 절대 금액** 기준. 사람 라벨로 보니 알려줄 만한지를 가른 것은 배수가 아니라 금액이었고, 기준을 금액으로 바꿔 홀드아웃(3~5월) 포착률 **26% → 45%** (McNemar p≈0.09로 유의하지는 않음, #159)
  - 월말 예측은 `누적 실측 + 남은 예정소비 + 변동 일평균 × 남은 일수`, 일평균은 이번 달과 과거 같은 달을 경과일 비율로 섞음
  - 절약 시뮬레이션의 방법·실현 가능성은 LLM이 아니라 **거래 데이터로 계산**하고, 열 때 **오늘 날짜로 다시 계산** (요청마다 LLM 호출 없음, #127)

- ✅ **LLM 응답 검사기와 재시도**
  - 응답의 숫자·기간·비율·대상 카테고리·감정 언급·톤을 재료와 대조하는 **규칙 기반 검사기** (주간·월말 별도)
  - 거절되면 **거절 이유별 힌트**를 붙여 재시도, 끝까지 실패하면 **템플릿으로 대체**
  - 블라인드 판정으로 찾은 회귀를 고친 예: 프롬프트 톤 개편 뒤 "이번 주 총지출" 누락 **87% → 0%** (사람·판정기 일치 κ 0.93, #140·#144)
  - LLM 판정기는 사람과의 일치도가 **주간 κ 0.20, 월말 κ 0.0**이라 품질 판정에 쓰지 않음. 대신 사람 블라인드 판정(판정자 2명 κ 1.0)으로 검사 규칙의 근거를 만듦 (#179)

- 🧪 **LLM 품질 평가 자동화 (테스트·CI)**
  - **L1 골든셋** — 과거 실험의 실제 오류 문장 86건으로 검사기 회귀 테스트, 놓치는 사례(known-miss)는 실패가 아닌 기록으로 관리 (#198)
  - **L2 실제 생성 평가** — 합성 시나리오 24개 × 3회를 실제 API로 생성해 develop 기준선과 **시나리오 단위로 짝지어 비교**, 결과를 PR 코멘트 하나로 갱신 (#201)
    - 같은 코드를 두 번 잰 **A/A 측정**으로 자연 변동(8.33%p)을 재고, 판정 기준을 **8.4%p**로 보정
    - 시나리오별 통과 확률로 4,000회 시뮬레이션해 오경보율 **약 0.5~3%** 확인
    - 매일 새벽 develop 기준선 갱신. 평가 대상 코드가 그대로면 LLM을 부르지 않음($0). 오류가 많거나 호출 상한에 걸린 결과는 기준선으로 저장하지 않음
  - **replay** — 저장된 실제 응답에 바뀐 검사기를 다시 돌려 오탐을 확인(LLM 호출 없음). 통과했던 응답 287개 중 의도한 3개만 새로 거절, 오탐 0 (#214)
  - **프롬프트 캐싱**으로 평가 1회 비용 $1.26 → 약 $0.5 (#189)

- 🛡 **장애 격리 — 장애 주입으로 원인 찾고 고치기 (#188)**
  - k6 부하 + 가짜 외부 서버로 장애를 주입하고, 수정 전후를 같은 시간대에 번갈아 측정. **사전 예측을 측정 전에 고정**하고 결과와 대조
  - **카카오 로그인**: 외부 호출 동안 DB 커넥션을 잡고 있어, 카카오가 느려지면 무관한 API까지 실패율 **약 97%**. 외부 호출을 트랜잭션 밖으로 옮겨 **0%** (3/3)
  - **AI 서버 `/health`**: 예산 산출용 600초 타임아웃을 같이 써서 Tomcat 스레드 200개 고갈, 실패율 **47.6%**. 타임아웃을 10초로 분리해 **0%**
  - **비밀번호 재설정 메일**: SMTP가 느리면 실패율 **99.9%**. 메일 발송을 전용 스레드로 분리해 **0%**
  - **커넥션 풀 교착 2건**: 커밋 직후 단계에서 `REQUIRES_NEW`가 두 번째 커넥션을 기다리며 풀 전체가 멈춤(재현 시 실패율 100%). 트랜잭션 경계를 다시 나눠 해결하고 재현 테스트 추가
  - **OSIV 끄기** (#210): 같은 부하에서 커넥션 점유 시간 **11~44% 감소**, 위 수정과 함께 회귀 없음 확인

- 📈 **부하 테스트와 병목 분석 (#186)**
  - Micrometer → Prometheus → Grafana, `pg_stat_statements`, JFR로 측정. 합성 데이터 사용자 5,000명·지출 416만 건
  - 열린 모델(arrival-rate) 부하로 coordinated omission 회피, 모든 실행에 유효성 검사(버린 반복·메모리·PC 상태)
  - 첫 병목: 인덱스 없는 `budget` 조회 하나가 **DB 실행 시간의 약 90%** → `(user_id, year_month)` 인덱스로 최대 처리 부하 **1.18~1.40배** (같은 PC 상대 비교)
  - 인덱스 뒤에도 한계가 1.2~1.4배에 그친 이유를 Hikari 풀 크기 실험과 JFR로 추적 — CPU가 한 곳에 몰리지 않음을 확인하고, 단정하지 않고 가설로 남김

- 🗄 **운영 DB 변경을 안전하게**
  - 스키마는 **Flyway만 관리**(`ddl-auto: none`), V1~V34
  - 운영 중 쓰기 차단을 피하려고 인덱스는 `CREATE INDEX CONCURRENTLY`로 생성. 트랜잭션 안에서 실행할 수 없어 **Java 마이그레이션 베이스 클래스**(`ConcurrentIndexMigration`)로 분리하고, Flyway의 트랜잭션 advisory lock과 교착하지 않게 설정
  - 배치(주간·월말 피드백, 월초 예산, 반복 지출)는 **ShedLock**으로 다중 인스턴스 중복 실행 방지

---

## 🛠 Tech Stack

### 🛠 Backend & Framework
<div>
  <img src="https://img.shields.io/badge/Java 21-007396?style=flat-square&logo=openjdk&logoColor=white">
  <img src="https://img.shields.io/badge/Spring Boot 3.5-6DB33F?style=flat-square&logo=springboot&logoColor=white">
  <img src="https://img.shields.io/badge/Spring Data JPA-6DB33F?style=flat-square&logo=hibernate&logoColor=white">
  <img src="https://img.shields.io/badge/Flyway-CC0200?style=flat-square&logo=flyway&logoColor=white">
  <img src="https://img.shields.io/badge/ShedLock-6DB33F?style=flat-square&logoColor=white">
  <img src="https://img.shields.io/badge/Gradle-02303A?style=flat-square&logo=gradle&logoColor=white">
</div>

### 🤖 AI
<div>
  <img src="https://img.shields.io/badge/Spring AI-6DB33F?style=flat-square&logo=spring&logoColor=white">
  <img src="https://img.shields.io/badge/Claude API (Anthropic)-D97757?style=flat-square&logo=anthropic&logoColor=white">
  <img src="https://img.shields.io/badge/RunPod (AI 예산 서버)-673AB7?style=flat-square&logoColor=white">
</div>

### 🔐 Authentication & Security
<div>
  <img src="https://img.shields.io/badge/Spring Security-6DB33F?style=flat-square&logo=springsecurity&logoColor=white">
  <img src="https://img.shields.io/badge/JWT-000000?style=flat-square&logo=jsonwebtokens&logoColor=white">
  <img src="https://img.shields.io/badge/Kakao Login-FFCD00?style=flat-square&logo=kakao&logoColor=black">
  <img src="https://img.shields.io/badge/Google Login-4285F4?style=flat-square&logo=google&logoColor=white">
</div>

### 🗄 Database
<div>
  <img src="https://img.shields.io/badge/PostgreSQL-4169E1?style=flat-square&logo=postgresql&logoColor=white">
  <img src="https://img.shields.io/badge/AWS RDS-527FFF?style=flat-square&logo=amazonrds&logoColor=white">
</div>

### ☁️ Cloud & DevOps
<div>
  <img src="https://img.shields.io/badge/AWS EC2-FF9900?style=flat-square&logo=amazonec2&logoColor=white">
  <img src="https://img.shields.io/badge/AWS ECR-FF9900?style=flat-square&logo=amazonaws&logoColor=white">
  <img src="https://img.shields.io/badge/Nginx-009639?style=flat-square&logo=nginx&logoColor=white">
  <img src="https://img.shields.io/badge/Docker-2496ED?style=flat-square&logo=docker&logoColor=white">
  <img src="https://img.shields.io/badge/GitHub Actions-2088FF?style=flat-square&logo=githubactions&logoColor=white">
</div>

### 💬 Notification
<div>
  <img src="https://img.shields.io/badge/Firebase Cloud Messaging-FFCA28?style=flat-square&logo=firebase&logoColor=black">
  <img src="https://img.shields.io/badge/Email (SMTP)-EA4335?style=flat-square&logo=gmail&logoColor=white">
</div>

### 📊 Monitoring & Load Test
<div>
  <img src="https://img.shields.io/badge/Micrometer-4DB33D?style=flat-square&logoColor=white">
  <img src="https://img.shields.io/badge/Prometheus-E6522C?style=flat-square&logo=prometheus&logoColor=white">
  <img src="https://img.shields.io/badge/Grafana-F46800?style=flat-square&logo=grafana&logoColor=white">
  <img src="https://img.shields.io/badge/k6-7D64FF?style=flat-square&logo=k6&logoColor=white">
  <img src="https://img.shields.io/badge/JFR-007396?style=flat-square&logo=openjdk&logoColor=white">
</div>

### 🧪 Docs & Test
<div>
  <img src="https://img.shields.io/badge/Swagger-85EA2D?style=flat-square&logo=swagger&logoColor=black">
  <img src="https://img.shields.io/badge/JUnit5-25A162?style=flat-square&logo=junit5&logoColor=white">
  <img src="https://img.shields.io/badge/Testcontainers-2496ED?style=flat-square&logoColor=white">
  <img src="https://img.shields.io/badge/Spotless-1E88E5?style=flat-square&logoColor=white">
</div>

---

## 🏗 Architecture

```mermaid
flowchart LR
    App[클라이언트 앱] -->|HTTPS| Nginx
    subgraph EC2
        Nginx --> API[Spring Boot API]
        API --> Batch[배치<br/>주간·월말 피드백 / 월초 예산 / 반복 지출<br/>ShedLock]
    end
    API --> RDS[(PostgreSQL<br/>RDS)]
    Batch --> RDS
    API -->|예산 산출 비동기| RunPod[AI 예산 서버<br/>RunPod]
    Batch -->|피드백 문장 생성| Claude[Claude API]
    API -->|소셜 로그인| OAuth[Kakao / Google]
    API -->|푸시| FCM[Firebase FCM]
    API -->|인증 메일| SMTP

    GH[GitHub Actions] -->|CI 테스트·이미지 빌드| ECR[AWS ECR]
    ECR -->|배포 명령| EC2
    GH -->|LLM 평가 PR 코멘트·야간 기준선| Claude
```

---

## 📖 API Documentation
* Swagger UI (DEV): [https://planus-dev.p-e.kr/swagger-ui/index.html](https://planus-dev.p-e.kr/swagger-ui/index.html)

---

## 📂 Directory Structure
```text
📦 src/main/java/com/planus/backend
 ├── 📁 domain                        # 핵심 비즈니스 로직
 │   ├── 📁 aifeedback                # 주간·월말 AI 피드백
 │   │   ├── 📁 core                      # 페이싱·이상치 탐지·월말 예측·피드백 유형
 │   │   ├── 📁 cause                     # 초과 원인 신호 (횟수·건당 금액·메모)
 │   │   ├── 📁 action                    # 절약 액션 계산
 │   │   ├── 📁 ai                        # 절약 액션 LLM 보강 (Tool Calling)
 │   │   ├── 📁 llm                       # 문장 생성·검사기·재시도·템플릿 대체, Claude 클라이언트
 │   │   ├── 📁 profile                   # 반응 기반 사용자 프로필 갱신
 │   │   └── 📁 batch                     # 주간(월 09:00)·월말(1일 03:00) 배치
 │   ├── 📁 aibudget                  # AI 예산 서버 연동, 산출 상태 관리, 소비 통계·또래 비교, FCM
 │   ├── 📁 savingssimulation         # 절약 제안·효과 시뮬레이션·예산 반영
 │   ├── 📁 expense                   # 지출 기록, 반복 지출 자동 등록
 │   ├── 📁 income                    # 수입 기록
 │   ├── 📁 home                      # 홈 화면 (요약·달력·일별·최근)
 │   ├── 📁 report                    # 월간 리포트
 │   ├── 📁 auth                      # 로그인·가입·토큰 재발급·비밀번호 재설정
 │   └── 📁 user                      # 프로필·저축 현황·회원 탈퇴
 │
 ├── 📁 global                        # 공통 모듈
 │   ├── 📁 apiPayload                # 공통 응답 · 에러 코드 · 예외 처리
 │   ├── 📁 config                    # 비동기 실행기 · Spring AI · Firebase · Swagger · JPA
 │   │   └── 📁 flyway                    # CONCURRENTLY 인덱스 마이그레이션 베이스
 │   ├── 📁 mail                      # 메일 발송
 │   └── 📁 security                  # JWT 필터 · Security 설정
 │
 └── 📁 db/migration                  # Java 마이그레이션 (V30·V34, CONCURRENTLY 인덱스)

📦 src/main/resources
 ├── 📄 application.yaml              # 기본 설정
 ├── 📄 application-aifeedback.yml    # AI 피드백 설정 (모델·임계값·배치)
 ├── 📄 application-dev.yml           # DEV
 ├── 📄 application-local.yaml        # 로컬
 ├── 📄 application-loadtest.yaml     # 부하 테스트
 └── 📁 db/migration                  # Flyway SQL 마이그레이션

📦 src/test                           # 단위·통합 테스트, LLM 평가 (골든셋·생성 평가·replay)
📦 loadtest                           # k6 시나리오 · 장애 주입 · Prometheus/Grafana · 분석 스크립트
📦 docs                               # 실험 결과 문서
 ├── 📁 ai-feedback                   # 피드백 품질 실험, 판정 기준서, LLM 평가
 └── 📁 performance                   # 부하 테스트 기준선, 장애 격리 실험 기록
📦 infra                              # EC2 배포 스크립트 · Nginx 설정
📄 .github/workflows                  # CI · DEV 배포 · LLM 평가
📄 Dockerfile · docker-compose.yml · build.gradle
```

---

## 🔬 Experiments
설계 → 측정 전 예측 고정 → 측정 → 예측과 대조 순서로 진행하고, 틀린 예측도 고치지 않고 남겼습니다.

| 주제 | 문서 |
|---|---|
| 부하 테스트 기준선, 장애 격리, OSIV | [`docs/performance/baseline.md`](docs/performance/baseline.md), [`186-experiment-log.md`](docs/performance/186-experiment-log.md) |
| 피드백 품질 블라인드 판정 | [`140-results.md`](docs/ai-feedback/140-results.md), [`144-results.md`](docs/ai-feedback/144-results.md), [`179-results.md`](docs/ai-feedback/179-results.md) |
| 이상치 노출 기준 (사람 라벨·홀드아웃) | [`159-results.md`](docs/ai-feedback/159-results.md) |
| LLM 평가 자동화 | [`eval-golden.md`](docs/ai-feedback/eval-golden.md), [`eval-generation.md`](docs/ai-feedback/eval-generation.md), [`201-aa-results.md`](docs/ai-feedback/201-aa-results.md), [`214-results.md`](docs/ai-feedback/214-results.md) |
| 프롬프트 캐싱 | [`189-results.md`](docs/ai-feedback/189-results.md) |

### 알려진 한계
- 지출·예산 같은 핵심 장부 엔티티(`Expense`, `Budget`, `BudgetCategory`)가 `aifeedback.entity`에 있어, 다른 도메인이 AI 피드백 패키지에 의존합니다. 동작에는 영향이 없지만 의존 방향이 반대입니다.
- 부하·장애 측정은 노트북 한 대의 Docker 환경에서 한 상대 비교입니다. 절대 처리량은 실서버와 다릅니다.

---

## 👨‍👩‍👧‍👦 Developer

| [@wonjun-lee-fcwj245](https://github.com/wonjun-lee-fcwj245) | [@yujeong430](https://github.com/yujeong430) |
|:------:|:------:|
| BE | BE |

---
