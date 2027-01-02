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

## Technical Highlights

### LLM 피드백 품질

- **계산은 코드, 문장은 LLM**
  - 문제: LLM에 계산까지 맡기면 틀린 숫자나 없는 원인을 지어낼 수 있습니다.
  - 해결: 이상치·월말 예측·초과 원인은 코드가 계산하고, LLM은 그 결과로 문장만 씁니다.
  - 결과: 절약 시뮬레이션도 LLM 호출 없이 오늘 날짜 기준으로 다시 계산합니다. ([#127](docs/ai-feedback/127-results.md))

- **틀린 문장을 거르는 검사기**
  - 문제: 주간 피드백의 87%가 첫 문장에서 이번 주 총지출을 빠뜨렸습니다. ([#140](docs/ai-feedback/140-results.md))
  - 해결: 필요한 수치를 프롬프트에 넣고 규칙으로 검사합니다. 틀리면 이유를 알려 다시 쓰게 하고, 끝내 틀리면 템플릿(미리 정한 문장)을 씁니다.
  - 결과: 같은 23주 데이터로 다시 재니 총지출 누락이 **87% → 0%** 였습니다. ([#144](docs/ai-feedback/144-results.md))

- **처음 보는 기간에서 과적합 찾기**
  - 문제: 조정에 쓰지 않은 기간으로 재니 응답의 48%가 검사를 통과하지 못해 템플릿으로 대체됐습니다. 특정 기간에만 맞춘 과적합이었습니다.
  - 해결: 너무 작은 절약 제안을 없애고, 큰 제안 두 개를 합친 효과를 계산해 LLM에 줬습니다.
  - 결과: 고친 뒤 같은 기간을 다시 재니 템플릿 대체가 **48% → 6%** 로 줄었습니다. ([PR #148](https://github.com/26Grad-FinAI/PlanUs-BE/pull/148))

- **LLM 판정기를 쓸 곳과 쓰지 않을 곳 구분**
  - 문제: LLM 판정기와 사람의 일치도(κ, 1은 완전 일치·0은 우연 수준)가 총지출 누락은 0.93, 주간 사실 오류는 0.20, 월말은 0.0이었습니다.
  - 해결: 일치도가 높은 총지출 누락만 성과 지표로 쓰고, 주간 사실 오류는 버전끼리 비교할 때만 참고했습니다. 월말은 사람이 버전을 모른 채(블라인드) 판정했습니다.
  - 결과: 월말 30건을 두 사람이 따로 판정해 모두 일치했습니다(κ 1.0, #184). ([#179](docs/ai-feedback/179-results.md))

- **검사기 회귀 테스트**
  - 문제: 검사기를 고치면 잡던 오류를 놓치거나 맞는 문장을 막을 수 있습니다.
  - 해결: 막아야 할 문장과 통과해야 할 문장 86건을 PR마다 검사하고, 저장해 둔 실제 응답도 다시 판정합니다. ([골든셋](docs/ai-feedback/eval-golden.md))
  - 결과: 검사기를 보완했을 때 통과했던 응답 287개 중 의도한 3개만 새로 거절됐습니다. ([#214](docs/ai-feedback/214-results.md))

- **LLM 생성 품질 자동 평가**
  - 문제: 프롬프트를 바꿀 때마다 품질 변화를 손으로 확인해야 했습니다.
  - 해결: 관련 코드가 바뀐 PR에서 합성 시나리오 24개를 3번씩 생성하고, develop과 비교해 댓글로 알립니다. ([평가 방법](docs/ai-feedback/eval-generation.md), [기준을 정한 측정](docs/ai-feedback/201-aa-results.md))
  - 결과: 반복되는 프롬프트를 캐싱해 평가 1회 비용을 **$1.26 → $0.54** 로 줄였습니다. ([#189](docs/ai-feedback/189-results.md))

### 장애 주입으로 결함 찾기

k6로 부하를 걸고 가짜 외부 서버를 느리게 만들어, 한 기능의 문제가 다른 API까지 멈추게 하는지 확인했습니다.
실패율은 그 기능과 무관한 API의 요청 실패율이고, 교착은 요청들이 서로 DB 커넥션을 기다리며 멈춘 상태입니다.

| 대상 | 문제 | 해결 | 결과 (수정 전 → 후) |
|---|---|---|---|
| 카카오 로그인 | 카카오 응답을 기다리는 동안 DB 커넥션을 점유 | 외부 호출을 트랜잭션 밖으로 이동 | 실패율 약 97% → 0% |
| AI 서버 상태 확인 | 600초 타임아웃 때문에 요청 스레드가 모두 대기 | 전용 타임아웃 10초로 분리 | 실패율 47.6% → 0% |
| 비밀번호 재설정 메일 | 메일 발송을 기다리는 동안 DB 커넥션을 점유 | 커밋 뒤 전용 스레드에서 발송, 타임아웃 5초 | 실패율 99.9% → 0% |
| 신규 가입 | 요청 하나가 커넥션 2개를 필요로 해 교착 | 가입 저장을 바깥 트랜잭션과 분리 | 실패율 100% → 0% |
| 프로필 저장 | 저장 직후 예산 요청이 두 번째 커넥션을 기다려 교착 | 트랜잭션이 끝난 뒤 예산 요청 | 교착 5/8회 → 0/8회 ([PR #222](https://github.com/26Grad-FinAI/PlanUs-BE/pull/222)) |
| 예산 산출 거부 처리 | 거부 상태를 저장할 두 번째 커넥션을 기다려 교착 | 커밋이 끝난 뒤 거부 처리 | 교착 5/5회 → 0/5회 (동시 40건 조건) |

카카오를 뺀 다섯 건은 수정 전후를 번갈아 측정했습니다. 카카오는 정상·장애 조건을 번갈아 쟀고, 수정 전 값은 같은 날 먼저 잰 것입니다. ([실험 기록 15절](docs/performance/186-experiment-log.md))

- **OSIV 끄기** (OSIV: 응답이 끝날 때까지 DB 연결을 유지할 수 있는 Spring 설정)
  - 문제: 외부 호출을 트랜잭션 밖으로 옮겨도 OSIV가 켜져 있으면 커넥션을 계속 점유했습니다.
  - 해결: OSIV를 끄고, 같은 부하에서 켬과 끔을 번갈아 3쌍 측정했습니다.
  - 결과: **평균 사용 중 커넥션 수가 11~44% 감소**했습니다. ([실험 기록 15-28](docs/performance/186-experiment-log.md))

### DB 성능과 변경 관리

- **가장 느린 조회에 인덱스 추가**
  - 문제: 지출 약 416만 건으로 부하 테스트를 하니 예산 조회 하나가 DB 실행 시간의 약 90%를 차지했습니다.
  - 해결: `budget (user_id, year_month)` 인덱스를 추가하고 수정 전후를 번갈아 측정했습니다.
  - 결과: **최대 처리 부하가 약 1.2배(하한 1.18배)** 로 늘었습니다. ([부하 테스트 결과](docs/performance/baseline.md))

- **쓰기를 막지 않는 인덱스 생성**
  - 문제: 일반적인 인덱스 생성은 끝날 때까지 테이블 쓰기를 막습니다.
  - 해결: 쓰기를 허용하는 `CREATE INDEX CONCURRENTLY`를 트랜잭션 밖에서 실행하는 공통 클래스를 만들었습니다.
  - 결과: 스키마 변경 V1~V34를 Flyway로 관리하고, V30·V34 인덱스를 이 방식으로 만듭니다.

- **배치 중복 실행 방지**
  - 문제: 서버가 여러 대면 같은 예약 작업이 동시에 실행될 수 있습니다.
  - 해결: DB 잠금으로 한 서버만 작업을 실행하게 하는 ShedLock을 적용했습니다.
  - 결과: 주간·월말 피드백, 월초 예산, 반복 지출 배치에 적용했습니다.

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

<img width="2442" height="2169" alt="KakaoTalk_20270102_142610139_01" src="https://github.com/user-attachments/assets/921fe6c8-6a29-4e77-95b9-fb8ba73259d5" />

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

## Experiments
부하·장애 측정은 로컬 Docker와 합성 부하로 했고, 피드백 품질은 본인 거래 데이터와 합성 시나리오로 평가했습니다.

부하·장애 실험과 프롬프트 캐싱은 측정 전에 예측을 git 태그(`exp…-prereg`)로 고정했고, 틀린 예측도 기록에 남겼습니다.

| 주제 | 문서 |
|---|---|
| 부하 테스트, 장애 주입, OSIV | [`baseline.md`](docs/performance/baseline.md), [`186-experiment-log.md`](docs/performance/186-experiment-log.md) |
| 프로필 저장 교착 재측정 | [PR #222](https://github.com/26Grad-FinAI/PlanUs-BE/pull/222) |
| 피드백 품질 블라인드 판정 | [`140-results.md`](docs/ai-feedback/140-results.md), [`144-results.md`](docs/ai-feedback/144-results.md), [`179-results.md`](docs/ai-feedback/179-results.md) |
| 처음 보는 기간의 과적합 확인 | [PR #148](https://github.com/26Grad-FinAI/PlanUs-BE/pull/148) |
| 이상치 알림 기준 | [`159-results.md`](docs/ai-feedback/159-results.md) |
| LLM 평가 자동화 | [`eval-golden.md`](docs/ai-feedback/eval-golden.md), [`eval-generation.md`](docs/ai-feedback/eval-generation.md), [`201-aa-results.md`](docs/ai-feedback/201-aa-results.md), [`214-results.md`](docs/ai-feedback/214-results.md) |
| 프롬프트 캐싱 | [`189-results.md`](docs/ai-feedback/189-results.md) |

---

## 👨‍👩‍👧‍👦 Developer

| [@wonjun-lee-fcwj245](https://github.com/wonjun-lee-fcwj245) | [@yujeong430](https://github.com/yujeong430) |
|:------:|:------:|
| BE | BE |

---
