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
  'report_monthly', 'stats_monthly', 'feedback_latest'];

// maxVUs 산정 (Little의 법칙: 동시 VU = 도착률 × 세션 시간)
//  - 세션 하나는 순차 단계 평균 2.55개(1 + 0.5 + 0.3 + 0.25 + 0.2 + 0.3)와 쉬는 시간 평균 약 4.8초로 이뤄진다.
//  - 서버가 무너져 단계마다 타임아웃(10초)에 가깝게 걸리면 세션 시간 ≈ 2.55 × 10 + 4.8 ≈ 30초.
//    실패하면 세션을 그만두므로(아래) 실제로는 이보다 짧다.
//  - spike 200세션/s × 30초 = 6,000 → 여유를 두고 10,000. k6 VU 하나는 이 PC에서 약 0.2MB.
//  - maxVUs만 크게 두면 안 된다. v1 stress 2차는 최대 VU 2,137로 상한(3,000)에 닿지 않았는데도 반복 2,925개를 버렸다.
//    실행 중에 VU를 새로 만드는 속도가 도착을 못 따라간 것으로 보인다(추정). 그래서 필요한 만큼 미리 만들어 둔다.
const MAX_VUS = parseInt(__ENV.MAX_VUS || '10000', 10);

const profiles = {
  smoke: { executor: 'constant-vus', vus: 1, duration: '30s' },
  // 평상시 부하 (예열에도 쓴다)
  load: {
    executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: __ENV.DURATION || '5m',
    preAllocatedVUs: 200, maxVUs: MAX_VUS,
  },
  // 한계점 찾기: 단계마다 30초 증가 + 2분 유지. 분석은 유지 구간의 앞 20초를 버린 100초.
  stress: {
    executor: 'ramping-arrival-rate', startRate: 5, timeUnit: '1s',
    preAllocatedVUs: 4000, maxVUs: MAX_VUS, // 120세션/s × 최대 약 30초 ≈ 3,600
    stages: [20, 40, 60, 80, 100, 120].flatMap((t) => [
      { target: t, duration: '30s' }, { target: t, duration: '2m' },
    ]),
  },
  // 월말 결산 알림 직후: 평상시의 10배가 10초 만에 몰렸다가 빠진다
  spike: {
    executor: 'ramping-arrival-rate', startRate: 5, timeUnit: '1s',
    preAllocatedVUs: 7000, maxVUs: MAX_VUS, // 200세션/s × 최대 약 30초 = 6,000
    stages: [
      { target: 5, duration: '1m' },
      { target: RATE * 10, duration: '10s' },
      { target: RATE * 10, duration: '1m' },
      { target: 5, duration: '10s' },
      { target: 5, duration: '1m' },
    ],
  },
};

export const options = {
  scenarios: { [PROFILE]: profiles[PROFILE] },
  thresholds: {
    // SLO (요청 단위). 타임아웃(10초)에 걸린 요청은 실패로 센다.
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
    { headers: { Authorization: `Bearer ${token(1)}` }, tags: { name: 'setup_check' } });
  if (r.status !== 200) throw new Error(`토큰 확인 실패: ${r.status} ${r.body}`);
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
  sessions.add(1);
  const userId = 1 + Math.floor(Math.random() * USERS);
  const params = (name) => ({
    headers: { Authorization: `Bearer ${token(userId)}`, 'Content-Type': 'application/json' },
    tags: { name },
    timeout: TIMEOUT,
  });
  const give = () => { abandoned.add(1); };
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
