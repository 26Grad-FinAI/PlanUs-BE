// PlanUs 부하 테스트 (#186). 사용법은 loadtest/README.md, 실행은 loadtest/run.sh 가 표준이다.
//   k6 run -e PROFILE=smoke  loadtest/k6/planus.js
//   k6 run -e PROFILE=load   -e RATE=20 -e DURATION=5m loadtest/k6/planus.js
//   k6 run -e PROFILE=stress loadtest/k6/planus.js
//   k6 run -e PROFILE=spike  -e RATE=20 loadtest/k6/planus.js
//
// 부하 모델: 열린 모델(arrival-rate). 새 세션은 서버 응답과 무관하게 정해진 속도로 도착한다.
//  - 닫힌 모델의 문제: VU가 응답을 기다린 뒤 다음 요청을 보내므로, 서버가 느려지면 부하 자체가 줄어든다.
//  - coordinated omission(CO)은 별개의 측정 문제: 지연을 "보내려던 시각"이 아니라 "실제로 보낸 시각"부터 재서
//    대기 시간이 빠진다. 열린 모델은 VU가 충분할 때만 CO를 피한다. VU가 모자라면 k6는 반복을 조용히 버리고
//    (dropped_iterations) 그만큼 부하와 지연이 빠진다. 그래서 dropped_iterations == 0 을 유효한 실행의 조건으로 건다.
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import { check, group, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:18080';
const USERS = parseInt(__ENV.USERS || '5000', 10); // seed.sql 의 users 와 맞춘다 (id 1..USERS)
const RATE = parseInt(__ENV.RATE || '20', 10); // load·spike: 평상시 초당 세션 시작 수
const PROFILE = __ENV.PROFILE || 'smoke';
// 클라이언트 타임아웃. k6 기본값(60초)은 실제 사용자가 기다리는 시간보다 훨씬 길어 실패를 과소평가한다.
// 모바일 앱의 실제 타임아웃을 확인하기 전까지 흔한 HTTP 클라이언트 기본값인 10초로 둔다.
const TIMEOUT = __ENV.TIMEOUT || '10s';
// loadtest/docker-compose.yml 의 JWT_SECRET 과 같아야 한다 (부하 테스트 전용 키)
// 기준일. seed.sql 의 asof 와 같아야 '이번 달' 데이터가 맞는다 (yyyy-MM-dd, 기본: 오늘)
const ASOF = __ENV.ASOF ? new Date(`${__ENV.ASOF}T12:00:00`) : new Date();
const JWT_SECRET = __ENV.JWT_SECRET || 'loadtest-only-secret-key-at-least-32-bytes-long!!';

const sessions = new Counter('planus_sessions');
const abandoned = new Counter('planus_sessions_abandoned');
const ENDPOINTS = ['home_summary', 'home_calendar', 'home_recent', 'home_daily', 'expense_create',
  'report_monthly', 'stats_monthly', 'feedback_latest', 'fault_kakao_login', 'fault_ai_health', 'fault_mail_reset', 'fault_profile_update'];

// 외부 의존성 장애 주입 (#188). FAULT_TARGET 이 있을 때만 켜진다. 기본(빈 값)은 기존 측정과 같다.
//  - 가짜 외부 서버(loadtest/fault/stub.py)의 모드를 FAULT_START_S 초에 FAULT_MODE 로 바꾸고,
//    같은 때부터 FAULT_DURATION_S 초 동안 장애 대상 API 를 FAULT_RATE/s 로 부른다. 통제 실행은 FAULT_MODE=ok.
//  - 장애 요청의 name 태그는 fault_* 라 분석(stages.py)에서 '무관한 API' 지표에서 빠진다.
const FAULT_TARGET = __ENV.FAULT_TARGET || ''; // '' | kakao | aihealth | mail | profile
const FAULT_MODE = __ENV.FAULT_MODE || 'ok'; // ok | delay | error500 | drop
const FAULT_DELAY = __ENV.FAULT_DELAY || '30';
const FAULT_RATE = parseInt(__ENV.FAULT_RATE || '5', 10);
const FAULT_START_S = parseInt(__ENV.FAULT_START_S || '60', 10);
const FAULT_DURATION_S = parseInt(__ENV.FAULT_DURATION_S || '240', 10);
// 동시 버스트(15-25): FAULT_BURST_AT_S 초에 장애 대상 API 를 FAULT_BURST 개 동시에 한 번씩 부른다. 기본 0 = 버스트 없음(기존 실행과 같다)
const FAULT_BURST = parseInt(__ENV.FAULT_BURST || '0', 10);
const FAULT_BURST_AT_S = parseInt(__ENV.FAULT_BURST_AT_S || '100', 10);
const STUB = __ENV.STUB_URL || 'http://stub:8099';
const FAULT_NAME = { kakao: 'fault_kakao_login', mail: 'fault_mail_reset', profile: 'fault_profile_update' }[FAULT_TARGET] || 'fault_ai_health';

// maxVUs 산정 (Little의 법칙: 동시 VU = 도착률 × 세션 시간)
//  - 세션 = 순차 단계(홈 묶음 1 + 일별·등록·리포트·통계·피드백 최대 5) + 쉬는 시간(최대 3+3+1+5+3 = 15초).
//  - 최악: 모든 단계가 10초 직전에 성공하면 포기하지 않으므로 6 × 10 + 15 = 75초.
//    평균: 2.55단계 × 10 + 약 4.8초 ≈ 30초. 처음에는 평균으로 잡았다가 최악값으로 바꿨다(3차 리뷰).
//  - spike 200 × 75 = 15,000, stress 120 × 75 = 9,000. VU 하나는 이 PC에서 약 0.2MB → 최대 약 3GB.
//  - maxVUs만 크게 두면 안 된다. v1 stress 2차는 최대 VU 2,137로 상한(3,000)에 닿지 않았는데도 반복 2,925개를 버렸다.
//    실행 중에 VU를 새로 만드는 속도가 도착을 못 따라간 것으로 보인다(추정). 그래서 필요한 만큼 미리 만들어 둔다.
// stress 최고 단계. 기본 20~120. 개선 후 120까지 통과하면 같은 절차로 140, 160, … 을 이어 붙인다(0-4 상한 규칙).
const STRESS_MAX = parseInt(__ENV.STRESS_MAX || '120', 10);
const STRESS_RATES = Array.from({ length: Math.floor(STRESS_MAX / 20) }, (_, i) => 20 * (i + 1));
const WORST_SESSION_S = 75;
const MAX_VUS = parseInt(__ENV.MAX_VUS || String(Math.max(16000, (Math.max(STRESS_MAX, RATE * 10) * WORST_SESSION_S) + 1000)), 10);

const profiles = {
  smoke: { executor: 'constant-vus', vus: 1, duration: '30s' },
  // 평상시 부하 (예열에도 쓴다)
  // 평상시 부하(예열)와 고정 도착률 측정(무릎 지점 확인, 0-4)에 쓴다
  load: {
    executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: __ENV.DURATION || '5m',
    preAllocatedVUs: Math.min(MAX_VUS, RATE * WORST_SESSION_S), maxVUs: MAX_VUS, // 도착률 × 최악 75초
  },
  // 한계점 찾기: 단계마다 30초 증가 + 2분 유지. 분석은 유지 구간의 앞 20초를 버린 100초.
  stress: {
    executor: 'ramping-arrival-rate', startRate: 5, timeUnit: '1s',
    preAllocatedVUs: STRESS_MAX * WORST_SESSION_S, maxVUs: MAX_VUS, // 최고 단계 × 최악 75초 (120 → 9,000)
    stages: STRESS_RATES.flatMap((t) => [
      { target: t, duration: '30s' }, { target: t, duration: '2m' },
    ]),
  },
  // 월말 결산 알림 직후: 평상시(초당 20세션)의 10배가 10초 만에 몰렸다가 빠진다. 전후는 조용한 시간대(5)
  spike: {
    executor: 'ramping-arrival-rate', startRate: 5, timeUnit: '1s',
    preAllocatedVUs: RATE * 10 * WORST_SESSION_S, maxVUs: MAX_VUS, // 200세션/s × 최악 75초 = 15,000
    stages: [
      { target: 5, duration: '1m' },
      { target: RATE * 10, duration: '10s' },
      { target: RATE * 10, duration: '1m' },
      { target: 5, duration: '10s' },
      // 회복을 끝까지 보려고 꼬리를 4분으로 둔다. 1분이면 "61초 만에 회복"과 "회복 못 함"을 구분할 수 없다
      { target: 5, duration: '4m' },
    ],
  },
};

export const options = {
  scenarios: {
    [PROFILE]: profiles[PROFILE],
    ...(FAULT_TARGET ? {
      fault_inject: { executor: 'shared-iterations', vus: 1, iterations: 1, startTime: `${FAULT_START_S}s`, exec: 'faultInject' },
      fault_calls: {
        executor: 'constant-arrival-rate', rate: FAULT_RATE, timeUnit: '1s', duration: `${FAULT_DURATION_S}s`,
        startTime: `${FAULT_START_S}s`, preAllocatedVUs: FAULT_RATE * 45, maxVUs: FAULT_RATE * 90, exec: 'faultCall',
      },
    } : {}),
    ...(FAULT_TARGET && FAULT_BURST > 0 ? {
      fault_burst: {
        executor: 'per-vu-iterations', vus: FAULT_BURST, iterations: 1, startTime: `${FAULT_BURST_AT_S}s`,
        maxDuration: '60s', exec: 'faultCall',
      },
    } : {}),
  },
  // 응답 본문을 버린다. check는 상태 코드만 보므로 결과에 영향이 없고, VU가 1만 개를 넘을 때 k6 메모리를 크게 줄인다.
  // 측정 조건이므로 기준선과 개선 후에 똑같이 적용한다(0-2). 본문이 필요한 요청만 responseType: 'text'를 준다.
  discardResponseBodies: true,
  thresholds: {
    // SLO. 지연은 성공한 요청만으로, 실패(타임아웃 10초 포함)는 실패율로 따로 판정한다.
    // 실패 요청을 지연에 넣으면 같은 실패가 두 번 세어진다. 세션 성공률은 analysis/stages.py 에서 판정한다.
    http_req_failed: ['rate<0.01'],
    'http_req_duration{expected_response:true}': ['p(95)<500', 'p(99)<1000'],
    // 실행 유효성: 반복을 하나라도 버렸으면 의도한 부하를 주지 못한 실행이다
    dropped_iterations: ['count==0'],
    // 엔드포인트별 지표를 요약에 남기기 위한 항상 통과하는 임계값 (k6는 임계값이 걸린 하위 지표만 요약에 넣는다)
    ...Object.fromEntries(ENDPOINTS.flatMap((n) => [
      [`http_req_duration{name:${n}}`, ['max>=0']],
      [`http_reqs{name:${n}}`, ['count>=0']],
    ])),
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

/**
 * 사용자 id 의 액세스 토큰을 만든다. 서버(JwtProvider)와 같은 형식: HS 서명, sub = 사용자 id.
 * 5,000명 전원에게 요청을 고르게 보내려고 로그인(bcrypt) 대신 테스트 전용 키로 직접 서명한다.
 */
function token(userId) {
  const now = Math.floor(Date.now() / 1000);
  const h = encoding.b64encode(JSON.stringify({ alg: 'HS256', typ: 'JWT' }), 'rawurl');
  const p = encoding.b64encode(JSON.stringify({ sub: String(userId), iat: now, exp: now + 7200 }), 'rawurl');
  return `${h}.${p}.${crypto.hmac('sha256', JWT_SECRET, `${h}.${p}`, 'base64rawurl')}`;
}

/** 시작 전 확인: 서명한 토큰이 서버에서 통과하는가 */
export function setup() {
  const r = http.get(`${BASE}/api/home/summary?yearMonth=${ym(ASOF)}`,
    { headers: { Authorization: `Bearer ${token(1)}` }, tags: { name: 'setup_check' }, responseType: 'text' });
  if (r.status !== 200) throw new Error(`토큰 확인 실패: ${r.status} ${r.body}`);
  // 시나리오 시작 시각. 요약 JSON(setup_data)에 남아 분석의 기준 시각(t0)이 된다. start_s 태그와 같은 기준이다
  return { t0Ms: Date.now() };
}

const pad = (n) => String(n).padStart(2, '0');
function ym(d) { return `${d.getFullYear()}-${pad(d.getMonth() + 1)}`; }
function ymd(d) { return `${ym(d)}-${pad(d.getDate())}`; }
function pick(arr) { return arr[Math.floor(Math.random() * arr.length)]; }

/**
 * 한 사용자의 앱 세션. 앱을 열면 홈 화면 API 3개를 동시에 부르고,
 * 이후 일부 사용자만 일별 상세·지출 등록·리포트·통계·AI 피드백으로 이어진다.
 * 비율은 실사용 로그가 없어 가정한 값이다 (문서에 기록).
 * 요청이 실패하거나 타임아웃이면 사용자가 앱을 닫는다고 보고 세션을 끝낸다.
 */
export default function () {
  // 세션 포기율은 '시작 시각' 기준으로 센다(0-4). 같은 창에서 포기 ÷ 시작으로 나누면, 급증 중에 시작한 세션이
  // 급증이 끝난 뒤의 창에서 포기로 잡혀 회복 직후 포기율이 부푼다. 그래서 시작 시각을 10초 단위로 태그에 남긴다.
  const startS = String(Math.floor((Date.now() - exec.scenario.startTime) / 10000) * 10);
  sessions.add(1, { start_s: startS });
  const userId = 1 + Math.floor(Math.random() * USERS);
  const params = (name) => ({
    headers: { Authorization: `Bearer ${token(userId)}`, 'Content-Type': 'application/json' },
    tags: { name },
    timeout: TIMEOUT,
  });
  const give = () => { abandoned.add(1, { start_s: startS }); };
  const now = ASOF;
  const thisMonth = ym(now);
  const lastMonth = ym(new Date(now.getFullYear(), now.getMonth() - 1, 1));

  let ok = true;
  group('home', () => {
    const res = http.batch([
      ['GET', `${BASE}/api/home/summary?yearMonth=${thisMonth}`, null, params('home_summary')],
      ['GET', `${BASE}/api/home/calendar?yearMonth=${thisMonth}`, null, params('home_calendar')],
      ['GET', `${BASE}/api/home/recent?yearMonth=${thisMonth}&size=20`, null, params('home_recent')],
    ]);
    res.forEach((r) => { ok = check(r, { 'home 200': (x) => x.status === 200 }) && ok; });
  });
  if (!ok) return give();
  sleep(1 + Math.random() * 2);

  if (Math.random() < 0.5) {
    const day = new Date(now.getFullYear(), now.getMonth(), 1 + Math.floor(Math.random() * now.getDate()));
    const r = http.get(`${BASE}/api/home/daily?date=${ymd(day)}`, params('home_daily'));
    if (!check(r, { 'daily 200': (x) => x.status === 200 })) return give();
    sleep(1 + Math.random() * 2);
  }

  if (Math.random() < 0.3) {
    const r = http.post(`${BASE}/api/expenses`, JSON.stringify({
      amount: 1000 + Math.floor(Math.random() * 30) * 500,
      title: '부하 테스트 등록',
      expenseDate: `${ymd(now)}T12:30:00`,
      categoryId: pick([1, 4, 7, 7, 7, 5]),
      emotion: pick(['NECESSARY', 'SATISFIED', 'IMPULSE']),
      isRecurring: false,
    }), params('expense_create'));
    if (!check(r, { 'create 201': (x) => x.status === 201 })) return give();
    sleep(1);
  }

  if (Math.random() < 0.25) {
    const month = Math.random() < 0.5 ? thisMonth : lastMonth;
    const r = http.get(`${BASE}/api/report/monthly?yearMonth=${month}`, params('report_monthly'));
    if (!check(r, { 'report 200': (x) => x.status === 200 })) return give();
    sleep(2 + Math.random() * 3);
  }

  if (Math.random() < 0.2) {
    const r = http.get(`${BASE}/api/spending-stats/monthly?yearMonth=${thisMonth}`, params('stats_monthly'));
    if (!check(r, { 'stats 200': (x) => x.status === 200 })) return give();
    sleep(1 + Math.random() * 2);
  }

  if (Math.random() < 0.3) {
    const r = http.get(`${BASE}/api/ai-feedback/weekly/latest`, params('feedback_latest'));
    if (!check(r, { 'feedback 200': (x) => x.status === 200 })) return give();
  }
}

/** 장애 시작: 가짜 외부 서버의 모드를 바꾼다(통제 실행은 ok 로 설정해 같은 호출 흐름을 남긴다) */
export function faultInject() {
  http.post(`${STUB}/admin/mode?mode=${FAULT_MODE}&delay=${FAULT_DELAY}`, null, { tags: { name: 'fault_admin' } });
}

/** 장애 대상 API 호출. 서버 쪽 제한 시간이 더 긴 경우를 보려고 클라이언트는 40초까지 기다린다 */
export function faultCall() {
  const tags = { name: FAULT_NAME };
  if (FAULT_TARGET === 'kakao') {
    http.post(`${BASE}/api/auth/oauth2/kakao`, JSON.stringify({ idToken: `fault-token-${Math.floor(Math.random() * 1000)}` }),
      { headers: { 'Content-Type': 'application/json' }, tags, timeout: '40s' });
  } else if (FAULT_TARGET === 'mail') {
    // 비밀번호 재설정 코드 발송(인증 불필요). seed.sql 의 LOCAL 사용자 이메일 lt{n}@loadtest.planus
    const n = 1 + Math.floor(Math.random() * USERS);
    http.post(`${BASE}/api/auth/password-reset/send`, JSON.stringify({ email: `lt${n}@loadtest.planus` }),
      { headers: { 'Content-Type': 'application/json' }, tags, timeout: '40s' });
  } else if (FAULT_TARGET === 'profile') {
    // 프로필 수정. 커밋 뒤 예산 산출 트리거(ProfileBudgetPlanTrigger)가 붙는다. 외부 장애 없이 동시 수정만 본다
    const userId = 1 + Math.floor(Math.random() * USERS);
    http.put(`${BASE}/api/users/me/profile`, JSON.stringify({
      age: 30, gender: 'MALE', monthlyIncome: 3000000,
      monthlyFixedExpenses: [], monthlySavingsGoal: 500000,
      employmentStatus: true, homeOwnership: false, selfIntroduction: null,
    }), { headers: { Authorization: `Bearer ${token(userId)}`, 'Content-Type': 'application/json' }, tags, timeout: '40s' });
  } else {
    const userId = 1 + Math.floor(Math.random() * USERS);
    http.get(`${BASE}/api/budget-plan/health`, { headers: { Authorization: `Bearer ${token(userId)}` }, tags, timeout: '40s' });
  }
}

export function handleSummary(data) {
  const out = __ENV.OUT || `loadtest/results/${PROFILE}-${Date.now()}.json`;
  return { [out]: JSON.stringify(data, null, 2), stdout: textSummary(data) };
}

/** 엔드포인트별 p50·p95·p99와 실행 유효성(버린 반복, 최대 VU) 요약 */
function textSummary(data) {
  const lines = [`\n=== ${PROFILE} 요약 ===`];
  const m = data.metrics;
  const v = (k, f, d = 0) => (m[k] ? m[k].values[f] : d);
  const fmt = (x) => (x === undefined ? '-' : x.toFixed(1));
  lines.push(`세션 ${v('planus_sessions', 'count')} (중도 포기 ${v('planus_sessions_abandoned', 'count')}),`
    + ` 요청 ${v('http_reqs', 'count')} (${v('http_reqs', 'rate').toFixed(1)}/s),`
    + ` 실패율 ${(v('http_req_failed', 'rate') * 100).toFixed(2)}% (타임아웃 ${TIMEOUT})`);
  lines.push(`버린 반복(dropped_iterations) ${v('dropped_iterations', 'count')}, 최대 VU ${v('vus_max', 'max')}`);
  lines.push('엔드포인트            count     p50     p95     p99     max (ms)');
  for (const n of ENDPOINTS) {
    const d = m[`http_req_duration{name:${n}}`];
    const c = m[`http_reqs{name:${n}}`];
    if (!d || !c || c.values.count === 0) continue;
    lines.push(`${n.padEnd(20)} ${String(c.values.count).padStart(6)} ${fmt(d.values.med).padStart(7)}`
      + ` ${fmt(d.values['p(95)']).padStart(7)} ${fmt(d.values['p(99)']).padStart(7)} ${fmt(d.values.max).padStart(7)}`);
  }
  for (const [name, t] of Object.entries(m)) {
    if (!t.thresholds || name.includes('{name:')) continue;
    for (const [expr, r] of Object.entries(t.thresholds)) lines.push(`${r.ok ? 'PASS' : 'FAIL'} ${name} ${expr}`);
  }
  return lines.join('\n') + '\n';
}
