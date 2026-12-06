// PlanUs 부하 테스트 (#186). 사용법은 loadtest/README.md
//   k6 run -e PROFILE=smoke  loadtest/k6/planus.js
//   k6 run -e PROFILE=load   -e RATE=50  loadtest/k6/planus.js
//   k6 run -e PROFILE=stress loadtest/k6/planus.js
//   k6 run -e PROFILE=spike  loadtest/k6/planus.js
//
// 부하 모델: 열린 모델(arrival-rate). 서버가 느려져도 정해진 속도로 새 사용자 세션이 도착한다.
// 닫힌 모델(VU가 응답을 기다린 뒤 다음 요청)은 서버가 느려지면 부하도 같이 줄어 지연을 과소평가한다(coordinated omission).
import http from 'k6/http';
import { check, group, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:18080';
const USERS = parseInt(__ENV.USERS || '5000', 10); // seed.sql 의 users 와 맞춘다
const LOGIN_POOL = parseInt(__ENV.LOGIN_POOL || '300', 10); // 미리 로그인해 둘 사용자 수
const RATE = parseInt(__ENV.RATE || '20', 10); // load: 초당 세션 시작 수
const PROFILE = __ENV.PROFILE || 'smoke';

const sessions = new Counter('planus_sessions');
const ENDPOINTS = ['home_summary', 'home_calendar', 'home_recent', 'home_daily', 'expense_create',
  'report_monthly', 'stats_monthly', 'feedback_latest'];

const profiles = {
  // 스크립트·데이터 확인용
  smoke: {
    executor: 'constant-vus', vus: 1, duration: '30s',
  },
  // 평상시 부하: 일정한 도착률로 5분
  load: {
    executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: '5m',
    preAllocatedVUs: 50, maxVUs: 1000,
  },
  // 한계점 찾기: 도착률을 단계적으로 올린다. 단계마다 2분 유지해 안정 상태를 본다.
  stress: {
    executor: 'ramping-arrival-rate', startRate: 5, timeUnit: '1s',
    preAllocatedVUs: 100, maxVUs: 3000,
    stages: [
      { target: 10, duration: '30s' }, { target: 10, duration: '2m' },
      { target: 20, duration: '30s' }, { target: 20, duration: '2m' },
      { target: 40, duration: '30s' }, { target: 40, duration: '2m' },
      { target: 60, duration: '30s' }, { target: 60, duration: '2m' },
      { target: 80, duration: '30s' }, { target: 80, duration: '2m' },
      { target: 100, duration: '30s' }, { target: 100, duration: '2m' },
      { target: 120, duration: '30s' }, { target: 120, duration: '2m' },
    ],
  },
  // 월말 결산 알림 직후: 평상시의 10배가 수 초 만에 몰렸다가 빠진다
  spike: {
    executor: 'ramping-arrival-rate', startRate: 5, timeUnit: '1s',
    preAllocatedVUs: 100, maxVUs: 3000,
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
  // 세션 한 번에 여러 API를 부르므로 SLO는 요청 단위로 건다
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{expected_response:true}': ['p(95)<500', 'p(99)<1000'],
    // 엔드포인트별 지표를 요약에 남기기 위한 항상 통과하는 임계값 (k6는 임계값이 걸린 하위 지표만 요약에 넣는다)
    ...Object.fromEntries(ENDPOINTS.flatMap((n) => [
      [`http_req_duration{name:${n}}`, ['max>=0']],
      [`http_reqs{name:${n}}`, ['count>=0']],
    ])),
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '10m',
};

/** 로그인 풀: bcrypt 로그인은 측정 대상이 아니므로 시작 전에 한 번만 한다. */
export function setup() {
  const tokens = [];
  const step = Math.max(1, Math.floor(USERS / LOGIN_POOL));
  for (let i = 0; i < LOGIN_POOL; i++) {
    const n = 1 + i * step;
    const res = http.post(`${BASE}/api/auth/login`,
      JSON.stringify({ email: `lt${n}@loadtest.planus`, password: 'Loadtest1!' }),
      { headers: { 'Content-Type': 'application/json' }, tags: { name: 'setup_login' } });
    if (res.status !== 200) throw new Error(`로그인 실패 lt${n}: ${res.status} ${res.body}`);
    tokens.push(res.json('result.accessToken'));
  }
  return { tokens };
}

const pad = (n) => String(n).padStart(2, '0');
function ym(d) { return `${d.getFullYear()}-${pad(d.getMonth() + 1)}`; }
function ymd(d) { return `${ym(d)}-${pad(d.getDate())}`; }
function pick(arr) { return arr[Math.floor(Math.random() * arr.length)]; }

/**
 * 한 사용자의 앱 세션. 앱을 열면 홈 화면 API 3개를 동시에 부르고,
 * 이후 일부 사용자만 일별 상세·리포트·통계·AI 피드백·지출 등록으로 이어진다.
 * 비율은 실사용 로그가 없어 가정한 값이다 (문서에 기록).
 */
export default function (data) {
  sessions.add(1);
  const token = data.tokens[Math.floor(Math.random() * data.tokens.length)];
  const auth = { headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' } };
  const now = new Date();
  const thisMonth = ym(now);
  const lastMonth = ym(new Date(now.getFullYear(), now.getMonth() - 1, 1));

  group('home', () => {
    const res = http.batch([
      ['GET', `${BASE}/api/home/summary?yearMonth=${thisMonth}`, null, { ...auth, tags: { name: 'home_summary' } }],
      ['GET', `${BASE}/api/home/calendar?yearMonth=${thisMonth}`, null, { ...auth, tags: { name: 'home_calendar' } }],
      ['GET', `${BASE}/api/home/recent?yearMonth=${thisMonth}&size=20`, null, { ...auth, tags: { name: 'home_recent' } }],
    ]);
    res.forEach((r) => check(r, { 'home 200': (x) => x.status === 200 }));
  });
  sleep(1 + Math.random() * 2);

  if (Math.random() < 0.5) {
    const day = new Date(now.getFullYear(), now.getMonth(), 1 + Math.floor(Math.random() * now.getDate()));
    const r = http.get(`${BASE}/api/home/daily?date=${ymd(day)}`, { ...auth, tags: { name: 'home_daily' } });
    check(r, { 'daily 200': (x) => x.status === 200 });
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
    }), { ...auth, tags: { name: 'expense_create' } });
    check(r, { 'create 201': (x) => x.status === 201 });
    sleep(1);
  }

  if (Math.random() < 0.25) {
    const month = Math.random() < 0.5 ? thisMonth : lastMonth;
    const r = http.get(`${BASE}/api/report/monthly?yearMonth=${month}`, { ...auth, tags: { name: 'report_monthly' } });
    check(r, { 'report 200': (x) => x.status === 200 });
    sleep(2 + Math.random() * 3);
  }

  if (Math.random() < 0.2) {
    const r = http.get(`${BASE}/api/spending-stats/monthly?yearMonth=${thisMonth}`,
      { ...auth, tags: { name: 'stats_monthly' } });
    check(r, { 'stats 200': (x) => x.status === 200 });
    sleep(1 + Math.random() * 2);
  }

  if (Math.random() < 0.3) {
    const r = http.get(`${BASE}/api/ai-feedback/weekly/latest`, { ...auth, tags: { name: 'feedback_latest' } });
    // 피드백이 아직 없는 사용자는 200 빈 결과 또는 404일 수 있다
    check(r, { 'feedback ok': (x) => x.status === 200 || x.status === 404 });
  }
}

export function handleSummary(data) {
  const out = __ENV.OUT || `loadtest/results/${PROFILE}-${Date.now()}.json`;
  return { [out]: JSON.stringify(data, null, 2), stdout: textSummary(data) };
}

/** 엔드포인트별 p95·p99·요청 수 요약 (k6 기본 요약에는 태그별 분리가 없다) */
function textSummary(data) {
  const lines = [`\n=== ${PROFILE} 요약 ===`];
  const m = data.metrics;
  const fmt = (v) => (v === undefined ? '-' : v.toFixed(1));
  lines.push(`세션 ${m.planus_sessions ? m.planus_sessions.values.count : 0}, 요청 ${m.http_reqs.values.count}`
    + ` (${m.http_reqs.values.rate.toFixed(1)}/s), 실패율 ${(m.http_req_failed.values.rate * 100).toFixed(2)}%`);
  lines.push('엔드포인트            count     p50     p95     p99     max (ms)');
  for (const n of ENDPOINTS) {
    const v = m[`http_req_duration{name:${n}}`];
    const c = m[`http_reqs{name:${n}}`];
    if (!v || !c || c.values.count === 0) continue;
    lines.push(`${n.padEnd(20)} ${String(c.values.count).padStart(6)} ${fmt(v.values.med).padStart(7)}`
      + ` ${fmt(v.values['p(95)']).padStart(7)} ${fmt(v.values['p(99)']).padStart(7)} ${fmt(v.values.max).padStart(7)}`);
  }
  for (const [name, t] of Object.entries(m)) {
    if (!t.thresholds || name.includes('{name:')) continue;
    for (const [expr, r] of Object.entries(t.thresholds)) lines.push(`${r.ok ? 'PASS' : 'FAIL'} ${name} ${expr}`);
  }
  return lines.join('\n') + '\n';
}
