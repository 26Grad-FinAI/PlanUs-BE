"""실행 하나의 단계별 지표를 뽑는다 (#186). 사용자(k6)·서버(앱)·컨테이너(앱·DB) 지표를 같은 구간에서 나란히 본다.

    python loadtest/analysis/stages.py <실행 디렉터리> stress    # 단계: 20,40,60,80,100,120 세션/s
    python loadtest/analysis/stages.py <실행 디렉터리> spike     # 구간: 평상시 / 급증 / 회복
    python loadtest/analysis/stages.py <실행 디렉터리> timeline  # 15초 간격 타임라인

- 실행 디렉터리: loadtest/run.sh 가 만든 loadtest/results/<실행 이름> (start.txt, containers.csv)
- 사용자 지표는 k6 가 remote write 로 보낸 지표(run 레이블)에서, 서버 지표는 앱 /actuator/prometheus 에서 온다.
- rate·increase 창은 수집 간격(5초)의 4배 이상(30초)으로 둔다 (T6).
- Windows 에서 localhost 가 IPv6 로 먼저 풀려 느려지므로 127.0.0.1 을 쓴다 (T6).
"""
import csv
import json
import math
import os
import sys
import urllib.parse
import urllib.request

PROM = "http://127.0.0.1:9090/api/v1/query"
SRV = 'uri!~"/actuator.*"'
NAN = float("nan")


def q(expr, t):
    url = PROM + "?" + urllib.parse.urlencode({"query": expr, "time": t})
    r = json.load(urllib.request.urlopen(url, timeout=20))["data"]["result"]
    if not r:
        return NAN
    v = r[0]["value"][1]
    return float(v) if v not in ("NaN", "+Inf", "-Inf") else NAN


def containers(run_dir):
    rows = []
    path = os.path.join(run_dir, "containers.csv")
    if not os.path.exists(path):
        return rows
    with open(path, encoding="utf-8") as f:
        for r in csv.DictReader(f):
            try:
                rows.append((int(r["epoch"]), r["container"], float(r["cpu_pct"] or "nan"),
                             float(r["mem_bytes"] or "nan"), float(r["swap_bytes"] or "nan")))
            except ValueError:
                continue
    return rows


def k6proc(run_dir):
    """k6 프로세스 CPU·메모리 (sample-k6.ps1)"""
    rows = []
    path = os.path.join(run_dir, "k6-process.csv")
    if not os.path.exists(path):
        return rows
    with open(path, encoding="utf-8-sig") as f:
        for r in csv.DictReader(f):
            try:
                rows.append((int(r["epoch"]), float(r["k6_cpu_pct"] or "nan"), float(r["k6_ws_mib"] or "nan")))
            except ValueError:
                continue
    return rows


def kstat(rows, a, b, idx, fn):
    vals = [r[idx] for r in rows if a <= r[0] <= b and not math.isnan(r[idx])]
    return fn(vals) if vals else NAN


def cstat(rows, c, a, b, idx, fn):
    vals = [r[idx] for r in rows if r[1] == c and a <= r[0] <= b and not math.isnan(r[idx])]
    return fn(vals) if vals else NAN


def window(run, rows, a, b, krows=()):
    """구간 [a, b] 의 지표 묶음"""
    w = f"{b - a}s"
    k6 = f'run="{run}",name!="setup_check"'
    reqs = q(f"sum(increase(k6_http_reqs_total{{{k6}}}[{w}]))", b)
    failed = q(f'sum(increase(k6_http_reqs_total{{{k6},expected_response="false"}}[{w}]))', b)
    failed = 0.0 if math.isnan(failed) else failed
    started = q(f'sum(increase(k6_planus_sessions_total{{run="{run}"}}[{w}]))', b)
    dropped = q(f'sum(increase(k6_dropped_iterations_total{{run="{run}"}}[{w}]))', b)
    dropped = 0.0 if math.isnan(dropped) else dropped

    def uq(x):
        return 1000 * q(f"histogram_quantile({x}, sum(increase(k6_http_req_duration_seconds{{{k6}}}[{w}])))", b)

    def sq(x):
        return 1000 * q(f"histogram_quantile({x}, sum by (le) (increase(http_server_requests_seconds_bucket{{{SRV}}}[{w}])))", b)

    MiB = 1024 * 1024
    return {
        "세션/s(시작)": started / (b - a),
        "버린반복": dropped,
        "req/s": reqs / (b - a),
        "실패%": 100 * failed / reqs if reqs else NAN,
        "사용자p50": uq(0.5), "사용자p95": uq(0.95), "사용자p99": uq(0.99),
        "서버p95": sq(0.95), "서버p99": sq(0.99),
        "Hikari대기평균": q(f"avg_over_time(hikaricp_connections_pending[{w}])", b),
        "Hikari대기최대": q(f"max_over_time(hikaricp_connections_pending[{w}])", b),
        "획득p99": 1000 * q(f"histogram_quantile(0.99, sum by (le) (increase(hikaricp_connections_acquire_seconds_bucket[{w}])))", b),
        "Tomcat바쁨": q(f"avg_over_time(tomcat_threads_busy_threads[{w}])", b),
        "앱CPU%": cstat(rows, "app", a, b, 2, lambda v: sum(v) / len(v)),
        "DB CPU%": cstat(rows, "db", a, b, 2, lambda v: sum(v) / len(v)),
        "앱메모리MiB최대": cstat(rows, "app", a, b, 3, max) / MiB,
        "앱스왑MiB최대": cstat(rows, "app", a, b, 4, max) / MiB,
        # 부하 발생기 자체가 막혔는지: 100 = 논리 코어 1개. 이 PC는 18스레드
        "k6 CPU%": kstat(krows, a, b, 1, lambda v: sum(v) / len(v)),
        "k6 메모리MiB최대": kstat(krows, a, b, 2, max),
    }


def find_t0(run, start, end):
    for t in range(start, end, 5):
        if q(f'sum(increase(k6_http_reqs_total{{run="{run}",name!="setup_check"}}[30s]))', t) > 0:
            return t - 30
    sys.exit("구간 안에서 시나리오 시작을 찾지 못했다")


def fmt(v):
    return "-" if math.isnan(v) else (f"{v:.0f}" if abs(v) >= 100 else f"{v:.1f}")


def print_table(label_name, rows_out):
    keys = list(rows_out[0][1].keys())
    print("| " + label_name + " | " + " | ".join(keys) + " |")
    print("|" + "---|" * (len(keys) + 1))
    for label, m in rows_out:
        print(f"| {label} | " + " | ".join(fmt(m[k]) for k in keys) + " |")


def main(run_dir, mode):
    run = os.path.basename(os.path.normpath(run_dir))
    start = int(open(os.path.join(run_dir, "start.txt")).read())
    end = int(open(os.path.join(run_dir, "end.txt")).read())
    rows = containers(run_dir)
    krows = k6proc(run_dir)
    t0 = find_t0(run, start, end)
    print(f"run={run} t0={t0}")
    out = []
    if mode == "stress":
        off = 0
        for rate in [20, 40, 60, 80, 100, 120]:
            off += 30
            out.append((rate, window(run, rows, t0 + off + 20, t0 + off + 120, krows)))
            off += 120
        print_table("목표 세션/s", out)
    elif mode == "spike":
        # 1분 평상시(5) → 10초 증가 → 1분 200 → 10초 감소 → 1분 회복
        for label, a, b in [("평상시 5/s", t0 + 15, t0 + 60), ("급증 200/s", t0 + 70, t0 + 130),
                            ("회복 5/s", t0 + 145, t0 + 200)]:
            out.append((label, window(run, rows, a, b, krows)))
        print_table("구간", out)
    elif mode == "timeline":
        for t in range(t0, end - 15, 15):
            out.append((t - t0, window(run, rows, t, t + 30, krows)))
        print_table("t(s)", out)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
