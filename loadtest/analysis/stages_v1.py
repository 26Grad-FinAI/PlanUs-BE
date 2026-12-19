"""[v1, 첫 기준선 재추출용] stress 실행의 단계별 지표를 Prometheus에서 뽑는다 (#186).

    python loadtest/analysis/stages.py <시작 epoch> <끝 epoch> 10,20,40,60,80,100,120

- 시나리오 시작(t0) = 홈 요약 요청이 처음 보인 시각. 로그인 준비 시간을 빼기 위해서다.
- 단계마다 30초 증가 + 2분 유지(k6/planus.js stress 프로필). 유지 구간의 앞 20초는 버리고 100초를 잰다.
- Windows에서 localhost가 IPv6로 먼저 풀려 요청마다 수 초 지연되므로 127.0.0.1을 쓴다.
"""
import json
import sys
import urllib.parse
import urllib.request

PROM = "http://127.0.0.1:9090/api/v1/query"
U = 'uri!~"/actuator.*",uri!="/api/auth/login"'


def q(expr, t):
    url = PROM + "?" + urllib.parse.urlencode({"query": expr, "time": t})
    r = json.load(urllib.request.urlopen(url, timeout=10))["data"]["result"]
    v = r[0]["value"][1] if r else "NaN"
    return float(v) if v not in ("NaN", "+Inf") else float("nan")


def main(start, end, rates):
    t0 = None
    for t in range(start, end, 5):
        # 수집 간격이 5초라 창은 15초 이상이어야 표본 2개가 잡힌다
        if q('sum(increase(http_server_requests_seconds_count{uri="/api/home/summary"}[15s]))', t) > 0:
            t0 = t - 10
            break
    if t0 is None:
        sys.exit("구간 안에서 시나리오 시작을 찾지 못했다")
    print(f"t0={t0}")
    print("목표세션/s  req/s   p50ms   p95ms   p99ms  CPU%  hikari활성 대기(평균/최대)  획득대기p99ms  tomcat바쁨")
    off = 0
    for rate in rates:
        off += 30
        a, b = t0 + off + 20, t0 + off + 120
        off += 120
        w = f"{b - a}s"
        rps = q(f"sum(increase(http_server_requests_seconds_count{{{U}}}[{w}]))", b) / (b - a)

        def pq(x):
            return 1000 * q(f"histogram_quantile({x}, sum by (le) (increase(http_server_requests_seconds_bucket{{{U}}}[{w}])))", b)

        cpu = q(f"avg_over_time(process_cpu_usage[{w}])", b) * 100
        act = q(f"avg_over_time(hikaricp_connections_active[{w}])", b)
        pend = q(f"avg_over_time(hikaricp_connections_pending[{w}])", b)
        pmax = q(f"max_over_time(hikaricp_connections_pending[{w}])", b)
        acq = 1000 * q(f"histogram_quantile(0.99, sum by (le) (increase(hikaricp_connections_acquire_seconds_bucket[{w}])))", b)
        busy = q(f"avg_over_time(tomcat_threads_busy_threads[{w}])", b)
        print(f"{rate:>8} {rps:7.1f} {pq(0.5):7.1f} {pq(0.95):7.1f} {pq(0.99):7.1f} {cpu:5.1f} {act:9.1f}"
              f" {pend:9.1f}/{pmax:<6.0f} {acq:12.1f} {busy:9.1f}")


if __name__ == "__main__":
    main(int(sys.argv[1]), int(sys.argv[2]), [int(x) for x in sys.argv[3].split(",")])
