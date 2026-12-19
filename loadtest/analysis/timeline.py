"""실행 구간의 15초 간격 타임라인을 Prometheus에서 뽑는다 (#186). spike 분석용.

    python loadtest/analysis/timeline.py <시작 epoch> <끝 epoch>

값이 비어 있는 구간은 Prometheus가 수집하지 못한 시간이다(앱이 지표 요청에 응답하지 못함).
"""
import json
import sys
import urllib.parse
import urllib.request

U = 'uri!~"/actuator.*",uri!="/api/auth/login"'
COLS = {
    "req/s": f"sum(rate(http_server_requests_seconds_count{{{U}}}[15s]))",
    "p95(s)": f"histogram_quantile(0.95,sum by(le)(rate(http_server_requests_seconds_bucket{{{U}}}[15s])))",
    "busy": "tomcat_threads_busy_threads",
    "h_active": "hikaricp_connections_active",
    "h_pending": "hikaricp_connections_pending",
    "acq_p99(s)": "histogram_quantile(0.99,sum by(le)(rate(hikaricp_connections_acquire_seconds_bucket[15s])))",
}


def series(expr, s, e):
    url = "http://127.0.0.1:9090/api/v1/query_range?" + urllib.parse.urlencode(
        {"query": expr, "start": s, "end": e, "step": 15})
    res = json.load(urllib.request.urlopen(url, timeout=10))["data"]["result"]
    return {int(t): float(v) for t, v in res[0]["values"]} if res else {}


def main(s, e):
    data = {k: series(v, s, e) for k, v in COLS.items()}
    ts = range(s, e + 1, 15)
    print("t(s) " + " ".join(f"{k:>10}" for k in COLS))
    for t in ts:
        print(f"{t - s:4d} " + " ".join(f"{data[k].get(t, float('nan')):10.2f}" for k in COLS))


if __name__ == "__main__":
    main(int(sys.argv[1]), int(sys.argv[2]))
