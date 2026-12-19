"""실행의 구간별 지표와 판정을 뽑는다 (#186). 판정 규칙은 docs/performance/186-experiment-log.md 0-4절을 그대로 구현한다.

    python loadtest/analysis/stages.py stress     <실행 디렉터리>   # 단계: 20,40,60,80,100,120 세션/s
    python loadtest/analysis/stages.py spike      <실행 디렉터리>   # 구간: 평상시 / 급증 / 회복 직후 / 꼬리 + 회복 시간
    python loadtest/analysis/stages.py fixed      <실행 디렉터리>   # 고정 도착률: 앞 60초를 뺀 나머지
    python loadtest/analysis/stages.py timeline   <실행 디렉터리>   # 15초 간격 타임라인
    python loadtest/analysis/stages.py bottleneck <실행 디렉터리>   # 자원별로 경계를 처음 넘은 시각 (첫 병목)
    python loadtest/analysis/stages.py judge      <디렉터리> <디렉터리> ...  # 여러 실행을 모아 0-4 규칙으로 판정

- 실행 디렉터리: loadtest/run.sh 가 만든 loadtest/results/<실행 이름> (start.txt, end.txt, containers.csv, k6-process.csv)
- 사용자 지연은 **성공한 요청만**(expected_response="true"), 실패는 요청 실패율·세션 포기율로 따로 본다.
- 세션 포기율은 **세션 시작 시각** 기준이다. k6 가 세션마다 시작 시각(시나리오 시작 기준 10초 단위)을 start_s 태그로 남긴다.
- rate·increase 창은 수집 간격(5초)의 6배인 30초 (T6). localhost 대신 127.0.0.1 (T6).
"""
import csv
import json
import math
import os
import sys
import urllib.parse
import urllib.request

PROM = "http://127.0.0.1:9090/api/v1/"
SRV = 'uri!~"/actuator.*"'
TOMCAT = 'name="http-nio-8080"'  # 측정 대상 커넥터
NAN = float("nan")
MiB = 1024 * 1024
STRESS_RATES = [20, 40, 60, 80, 100, 120]  # 기본 단계. 실행마다 params.txt 의 stress_max 로 늘어날 수 있다(0-4 상한 규칙)
SPIKE_END = 140  # 시나리오 시작 기준 급증이 끝나 5로 돌아온 시각(1분 + 10초 + 1분 + 10초)
SPIKE_TAIL = 240  # 그 뒤 꼬리 4분
FIXED_SKIP = 60  # 고정 도착률 실행에서 버리는 앞부분
# 표시 경계 (0-4). 판정에는 쓰지 않고 해석에 주의하라는 표시만 한다
FLAG_THROTTLE_PCT = 5
FLAG_BLOCKED_MS = 10


def _get(path, params):
    url = PROM + path + "?" + urllib.parse.urlencode(params)
    return json.load(urllib.request.urlopen(url, timeout=30))["data"]["result"]


def _f(v):
    return float(v) if v not in ("NaN", "+Inf", "-Inf") else NAN


def q(expr, t):
    r = _get("query", {"query": expr, "time": t})
    return _f(r[0]["value"][1]) if r else NAN


def qr(expr, a, b, step=5):
    r = _get("query_range", {"query": expr, "start": a, "end": b, "step": step})
    return {int(float(t)): _f(v) for t, v in r[0]["values"]} if r else {}


def z(v):
    return 0.0 if math.isnan(v) else v


def read_csv(path, cols):
    rows = []
    if not os.path.exists(path):
        return rows
    with open(path, encoding="utf-8-sig") as f:
        for r in csv.DictReader(f):
            try:
                row = {"t": int(r["epoch"])}
                for c in cols:
                    v = r.get(c)
                    row[c] = v if c == "container" else (float(v) if v not in (None, "") else NAN)
                rows.append(row)
            except ValueError:
                continue
    return rows


def stat(rows, a, b, col, fn, container=None):
    vals = [r[col] for r in rows if a <= r["t"] <= b and (container is None or r.get("container") == container)
            and not math.isnan(r[col])]
    return fn(vals) if vals else NAN


def avg(v):
    return sum(v) / len(v)


class Run:
    def __init__(self, run_dir):
        self.dir = run_dir
        self.name = os.path.basename(os.path.normpath(run_dir))
        self.start = int(open(os.path.join(run_dir, "start.txt")).read())
        self.end = int(open(os.path.join(run_dir, "end.txt")).read())
        self.rows = read_csv(os.path.join(run_dir, "containers.csv"),
                             ["container", "cpu_pct", "mem_bytes", "swap_bytes", "anon_bytes", "throttled_pct", "psi_some10"])
        self.krows = read_csv(os.path.join(run_dir, "k6-process.csv"), ["k6_cpu_pct", "k6_ws_mib", "cpu_perf_pct"])
        self.t0 = self._find_t0()
        self._by_start = None
        params = {}
        pf = os.path.join(run_dir, "params.txt")
        if os.path.exists(pf):
            params = dict(kv.split("=", 1) for kv in open(pf).read().split() if "=" in kv)
        smax = int(params.get("stress_max", "120"))
        self.rates = [20 * (i + 1) for i in range(smax // 20)]

    def _find_t0(self):
        """시나리오 시작 시각. k6 setup()이 남긴 값(setup_data.t0Ms)을 쓴다. start_s 태그와 같은 기준이라
        구간 경계(모두 10초 단위)가 태그 구간과 맞는다. 없으면(옛 실행) Prometheus 에서 5초 해상도로 추정한다."""
        sj = os.path.join(self.dir, "k6-summary.json")
        if os.path.exists(sj):
            sd = json.load(open(sj, encoding="utf-8")).get("setup_data") or {}
            if sd.get("t0Ms"):
                return int(round(sd["t0Ms"] / 1000))
        for t in range(self.start, self.end, 5):
            if q(f'sum(increase(k6_http_reqs_total{{run="{self.name}",name!~"setup_check|fault_.*"}}[30s]))', t) > 0:
                return t - 30
        sys.exit(f"{self.name}: 구간 안에서 시나리오 시작을 찾지 못했다")

    def by_start(self):
        """{시작 시각(초, 10초 단위): (시작 세션 수, 그중 포기 수)} — 실행이 끝난 시점의 누적값"""
        if self._by_start is None:
            d = f"{self.end - self.start + 120}s"
            t = self.end + 30
            sel = f'run="{self.name}"'
            st = _get("query", {"query": f"sum by (start_s) (max_over_time(k6_planus_sessions_total{{{sel}}}[{d}]))", "time": t})
            ab = _get("query", {"query": f"sum by (start_s) (max_over_time(k6_planus_sessions_abandoned_total{{{sel}}}[{d}]))", "time": t})
            abd = {int(r["metric"].get("start_s", -1)): _f(r["value"][1]) for r in ab}
            self._by_start = {int(r["metric"].get("start_s", -1)): (_f(r["value"][1]), abd.get(int(r["metric"].get("start_s", -1)), 0.0))
                              for r in st}
        return self._by_start

    def abandon_pct(self, oa, ob):
        """시나리오 시작 기준 [oa, ob) 초에 **시작한** 세션의 포기율"""
        cells = [v for k, v in self.by_start().items() if oa <= k < ob]
        s = sum(c[0] for c in cells)
        return 100 * sum(c[1] for c in cells) / s if s else NAN

    def window(self, a, b):
        w = f"{b - a}s"
        k6 = f'run="{self.name}",name!~"setup_check|fault_.*"'
        reqs = q(f"sum(increase(k6_http_reqs_total{{{k6}}}[{w}]))", b)
        failed = z(q(f'sum(increase(k6_http_reqs_total{{{k6},expected_response="false"}}[{w}]))', b))
        started = z(q(f'sum(increase(k6_planus_sessions_total{{run="{self.name}"}}[{w}]))', b))
        dropped = z(q(f'sum(increase(k6_dropped_iterations_total{{run="{self.name}"}}[{w}]))', b))

        def uq(x):
            return 1000 * q(f'histogram_quantile({x}, sum(increase(k6_http_req_duration_seconds{{{k6},expected_response="true"}}[{w}])))', b)

        def sq(x):
            return 1000 * q(f"histogram_quantile({x}, sum by (le) (increase(http_server_requests_seconds_bucket{{{SRV}}}[{w}])))", b)

        rows, krows = self.rows, self.krows
        m = {
            "세션/s(시작)": started / (b - a),
            "세션포기%(시작기준)": self.abandon_pct(a - self.t0, b - self.t0),
            "버린반복": dropped,
            "req/s": z(reqs) / (b - a),
            "요청실패%": 100 * failed / reqs if reqs else NAN,
            "사용자p50": uq(0.5), "사용자p95": uq(0.95), "사용자p99": uq(0.99),
            "서버p95": sq(0.95), "서버p99": sq(0.99),
        }
        m["대기근사p95"] = m["사용자p95"] - m["서버p95"]  # 분위수끼리의 차라 근사
        m.update({
            "Hikari대기평균": q(f"avg_over_time(hikaricp_connections_pending[{w}])", b),
            "Hikari대기최대": q(f"max_over_time(hikaricp_connections_pending[{w}])", b),
            "획득p99": 1000 * q(f"histogram_quantile(0.99, sum by (le) (increase(hikaricp_connections_acquire_seconds_bucket[{w}])))", b),
            "Tomcat바쁨": q(f"avg_over_time(tomcat_threads_busy_threads{{{TOMCAT}}}[{w}])", b),
            "앱CPU%": stat(rows, a, b, "cpu_pct", avg, "app"),
            "DB CPU%": stat(rows, a, b, "cpu_pct", avg, "db"),
            "앱스로틀%": stat(rows, a, b, "throttled_pct", avg, "app"),
            "DB스로틀%": stat(rows, a, b, "throttled_pct", avg, "db"),
            "앱anon MiB최대": stat(rows, a, b, "anon_bytes", max, "app") / MiB,
            "앱스왑MiB최대": stat(rows, a, b, "swap_bytes", max, "app") / MiB,
            "앱메모리PSI최대": stat(rows, a, b, "psi_some10", max, "app"),
            "k6 CPU%": stat(krows, a, b, "k6_cpu_pct", avg),
            "k6 MiB최대": stat(krows, a, b, "k6_ws_mib", max),
            "k6 blocked p99": 1000 * q(f"histogram_quantile(0.99, sum(increase(k6_http_req_blocked_seconds{{{k6}}}[{w}])))", b),
            "PC CPU성능%": stat(krows, a, b, "cpu_perf_pct", avg),
        })
        flags = []
        if max(z(m["앱스로틀%"]), z(m["DB스로틀%"])) > FLAG_THROTTLE_PCT:
            flags.append("스로틀")
        if z(m["k6 blocked p99"]) > FLAG_BLOCKED_MS:
            flags.append("blocked")
        m["표시"] = ",".join(flags) or "-"
        m["SLO"] = "통과" if slo_pass(m) else "위반"
        return m


def slo_pass(m):
    """0-4: 성공 요청 p95 < 500, p99 < 1000, 세션 포기율(시작 기준) < 1%, 요청 실패율 < 1%"""
    vals = [m["사용자p95"], m["사용자p99"], m["세션포기%(시작기준)"], m["요청실패%"]]
    if any(math.isnan(v) for v in vals):
        return False
    return m["사용자p95"] < 500 and m["사용자p99"] < 1000 and m["세션포기%(시작기준)"] < 1 and m["요청실패%"] < 1


def fmt(v):
    if isinstance(v, str):
        return v
    return "-" if math.isnan(v) else (f"{v:.0f}" if abs(v) >= 100 else f"{v:.1f}")


def print_table(label_name, rows_out):
    keys = list(rows_out[0][1].keys())
    print("| " + label_name + " | " + " | ".join(keys) + " |")
    print("|" + "---|" * (len(keys) + 1))
    for label, m in rows_out:
        print(f"| {label} | " + " | ".join(fmt(m[k]) for k in keys) + " |")


def stress_windows(r):
    """단계마다 30초 증가 + 120초 유지, 유지 구간 앞 20초를 뺀 100초. 경계가 모두 10초 단위라 start_s 구간과 맞는다"""
    out, off = [], 0
    for rate in r.rates:
        off += 30
        out.append((rate, r.t0 + off + 20, r.t0 + off + 120))
        off += 120
    return out


def latency_fail_series(r, a, b):
    """30초 창, 5초 간격: 성공 요청 p95·p99, 요청 실패 비율. (회복·첫 병목 판정용. 세션 포기는 시작 기준이라 시계열에 쓰지 않는다)"""
    k6 = f'run="{r.name}",name!~"setup_check|fault_.*"'
    p95 = qr(f'1000 * histogram_quantile(0.95, sum(increase(k6_http_req_duration_seconds{{{k6},expected_response="true"}}[30s])))', a, b)
    p99 = qr(f'1000 * histogram_quantile(0.99, sum(increase(k6_http_req_duration_seconds{{{k6},expected_response="true"}}[30s])))', a, b)
    rf = qr(f'(sum(increase(k6_http_reqs_total{{{k6},expected_response="false"}}[30s])) or vector(0)) / sum(increase(k6_http_reqs_total{{{k6}}}[30s]))', a, b)
    return p95, p99, rf


def latency_fail_ok(t, p95, p99, rf):
    a, b, c = p95.get(t, NAN), p99.get(t, NAN), rf.get(t, NAN)
    return not any(math.isnan(x) for x in (a, b, c)) and a < 500 and b < 1000 and c < 0.01


def rolling(rows, ts, col, container=None):
    return {t: stat(rows, t - 30, t, col, avg, container) for t in ts}


def first_sustained(ts, series, cond, n=2):
    """연속 n 개 점(5초 간격, n=2 → 10초) 이상 조건을 지킨 첫 시각. 단계 증가 직후 한 번 튀는 것은 세지 않는다"""
    run = 0
    for i, t in enumerate(ts):
        v = series.get(t, NAN)
        run = run + 1 if (not math.isnan(v) and cond(v)) else 0
        if run >= n:
            return ts[i - n + 1]
    return None


def bottleneck(r):
    """자원별로 경계(0-4)를 처음 넘은 시각. 모든 지표가 같은 30초 이동 평균·5초 간격이라 지연이 같다.
    반환: (첫 병목 자원 집합, {자원: 시각 또는 None})"""
    a, b = r.t0 + 30, r.end
    ts = list(range(a, b + 1, 5))
    series = {
        "DB CPU": (rolling(r.rows, ts, "cpu_pct", "db"), lambda v: v >= 180),
        "앱 CPU": (rolling(r.rows, ts, "cpu_pct", "app"), lambda v: v >= 180),
        "Hikari": (qr("avg_over_time(hikaricp_connections_pending[30s])", a, b), lambda v: v > 1),
        "Tomcat": (qr(f"avg_over_time(tomcat_threads_busy_threads{{{TOMCAT}}}[30s])", a, b), lambda v: v >= 190),
        "메모리": ({t: stat(r.rows, t - 10, t, "psi_some10", max, "app") for t in ts}, lambda v: v > 10),
    }
    first = {name: first_sustained(ts, sr, cond) for name, (sr, cond) in series.items()}
    u = latency_fail_series(r, a, b)
    slo_break = next((t for t in ts if t in u[0] and not latency_fail_ok(t, *u)), None)
    hits = sorted(t for t in first.values() if t is not None)
    top = frozenset(n for n, t in first.items() if hits and t == hits[0])
    return top, first, slo_break


def stage_of(r, t):
    off = t - r.t0
    i = int(off // 150)
    return f"{r.rates[i]}/s" if "stress" in r.name and 0 <= i < len(r.rates) else ""


def label(top):
    return "없음" if not top else (" · ".join(sorted(top)) + (" (동시)" if len(top) > 1 else ""))


def print_bottleneck(r):
    top, first, slo_break = bottleneck(r)
    print("| 자원 | 처음 넘은 시각(시작+초, 10초 이상 유지) | 단계 |")
    print("|---|---|---|")
    for name, t in sorted(first.items(), key=lambda kv: (kv[1] is None, kv[1] or 0)):
        print(f"| {name} | {'넘지 않음' if t is None else t - r.t0} | {'' if t is None else stage_of(r, t)} |")
    print(f"| (결과) 지연·요청 실패 SLO 위반 | {'없음' if slo_break is None else slo_break - r.t0} | "
          f"{'' if slo_break is None else stage_of(r, slo_break)} |")
    print(f"\n첫 병목: {label(top)}")
    if r.rows and any(row.get("container") == "app" for row in r.rows):
        st = open(os.path.join(r.dir, "app-state.txt")).read().strip() if os.path.exists(os.path.join(r.dir, "app-state.txt")) else ""
        if "oom=true" in st or ("restarts=" in st and "restarts=0 " not in st):
            print(f"앱 재시작·OOM: {st} (메모리 포화로 기록)")


def recovery(r):
    """급증이 끝난 뒤, 30초 창에서 성공 요청 p95 < 500·p99 < 1000·요청 실패 < 1% 를 처음 지킨 창의 끝 시각까지"""
    e = r.t0 + SPIKE_END
    a, b = e + 5, min(r.end, e + SPIKE_TAIL)
    u = latency_fail_series(r, a, b)
    ok = next((t for t in range(a, b + 1, 5) if latency_fail_ok(t, *u)), None)
    return None if ok is None else ok - e, b - e


def judge(dirs):
    """0-4 규칙: 단계별 통과 3/3 확정, 2/3 → 5회 중 4회 이상, 그 외 불통과. 첫 병목은 3회 중 2회 이상 같으면 그것"""
    runs = [Run(d) for d in dirs]
    stress = [r for r in runs if "stress" in r.name]
    if stress:
        print(f"## stress 단계별 SLO ({len(stress)}회)\n")
        rates = sorted({x for r in stress for x in r.rates})
        res = {rate: [] for rate in rates}
        k6lim = {rate: False for rate in rates}
        for r in stress:
            for rate, a, b in stress_windows(r):
                m = r.window(a, b)
                res[rate].append(slo_pass(m))
                # 단계별 부하 발생기 유효성: 그 단계에서 반복을 버렸거나 k6 CPU 가 PC 의 50% 이상이면 k6 한계
                if z(m["버린반복"]) > 0 or z(m["k6 CPU%"]) >= 900:
                    k6lim[rate] = True
        print("| 단계 | " + " | ".join(r.name for r in stress) + " | 판정 |")
        print("|---|" + "---|" * (len(stress) + 1))
        best, stop, pending, fails, k6stop = None, False, [], 0, None
        for rate in rates:
            p, n = sum(res[rate]), len(res[rate])
            if k6lim[rate]:
                v = "k6 한계"
            elif n < 3:
                v = "보류: 3회 미만"
            elif n == 3 and p == 3:
                v = "통과"
            elif n == 3 and p == 2:
                v = "보류: 같은 배치 조건으로 2회 더"
            elif n >= 5:
                v = "통과" if p >= 4 else "불통과"
            else:
                v = "불통과"
            print(f"| {rate} | " + " | ".join("○" if x else "×" for x in res[rate]) + f" | {v} ({p}/{n}) |")
            if v.startswith("보류"):
                pending.append(rate)
            if v == "k6 한계" and k6stop is None:
                k6stop = rate
            # 단조성: 낮은 단계가 불통과·보류·k6 한계면 그 위는 최대 부하로 쓰지 않는다
            if v == "통과" and not stop:
                best = rate
            elif v != "통과":
                stop = True
            # 상한 규칙: 연속 2단계 불통과면 그 위 단계는 보지 않는다
            fails = fails + 1 if v == "불통과" else 0
            if fails >= 2 or v == "k6 한계":
                break
        msg = f"{best}세션/s" if best else "없음"
        if k6stop is not None and best is not None and k6stop == best + 20:
            msg = f"{best}세션/s 이상 (k6 한계로 {k6stop}에서 판정 불가)"
        elif best == rates[-1]:
            msg = f"{best}세션/s 이상 — 최고 단계까지 통과. 0-4 상한 규칙대로 STRESS_MAX 를 늘려 다시 잰다"
        print(f"\n최대 처리 가능 부하(단계형): {msg}" + (f" — 보류 단계 {pending}가 있어 확정 전" if pending else ""))
        tops = [bottleneck(r)[0] for r in stress]
        print("\n첫 병목(실행별): " + " / ".join(f"{r.name}: {label(t)}" for r, t in zip(stress, tops)))
        common = max(set(tops), key=tops.count) if tops else None
        verdict = label(common) if common is not None and tops.count(common) >= 2 else "미확정 (실행마다 다름)"
        print(f"첫 병목(판정, 같은 결과 2회 이상): {verdict}")
    spikes = [r for r in runs if "spike" in r.name]
    if spikes:
        print(f"\n## spike 회복 시간 ({len(spikes)}회)\n")
        for r in spikes:
            rec, lim = recovery(r)
            print(f"- {r.name}: " + (f"> {lim}초 (끝까지 회복 못 함)" if rec is None else f"{rec}초"))


def main(mode, args):
    if mode == "judge":
        return judge(args)
    r = Run(args[0])
    print(f"run={r.name} t0={r.t0}")
    if mode == "stress":
        print_table("목표 세션/s", [(rate, r.window(a, b)) for rate, a, b in stress_windows(r)])
    elif mode == "spike":
        e = r.t0 + SPIKE_END
        out = [(lab, r.window(a, b)) for lab, a, b in [
            # 경계를 10초 단위로 맞춘다(start_s 구간과 정렬)
            ("평상시 5/s", r.t0 + 20, r.t0 + 60), ("급증 200/s", r.t0 + 70, r.t0 + 130),
            ("회복 직후", e + 10, e + 60), ("꼬리", e + 60, min(r.end, e + SPIKE_TAIL))]]
        print_table("구간", out)
        rec, lim = recovery(r)
        print("\n회복 시간: " + (f"> {lim}초 (끝까지 회복 못 함)" if rec is None else f"{rec}초 (30초 창의 끝 시각 기준, 5초 해상도)"))
    elif mode == "fixed":
        print_table("구간", [("고정 도착률", r.window(r.t0 + FIXED_SKIP, r.end - 5))])
    elif mode == "timeline":
        print_table("t(s)", [(t - r.t0, r.window(t, t + 30)) for t in range(r.t0, r.end - 15, 15)])
    elif mode == "bottleneck":
        print_bottleneck(r)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2:])
