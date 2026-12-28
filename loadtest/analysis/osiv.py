"""#210 OSIV 켬/끔 처리량·꼬리 비교 (186-experiment-log 15-27절 E1). 고정 도착률 실행마다 한 줄.
    python loadtest/analysis/osiv.py loadtest/results/ab-osiv-*-140-*

창은 stages.py fixed와 같다(앞 60초 제외, 끝 5초 제외). 추가 지표:
- 커넥션 점유(개): increase(hikaricp_connections_usage_seconds_sum) / 창 길이. 커넥션이 빌려져 있던 시간의 합을 시간으로 나눈 값이라
  '평균 사용 중 커넥션 수'와 같다(5초 간격 게이지보다 빠짐이 없다). OSIV를 끄면 이 값이 줄어야 한다.
- 빌림/s: increase(hikaricp_connections_usage_seconds_count) / 창 길이. OSIV를 끄면 요청당 빌림 횟수가 늘 수 있다.
- 빌림당 점유(ms): 위 둘의 비.
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import stages as S  # noqa: E402


def osiv(d):
    p = os.path.join(d, "osiv.txt")
    return open(p).read().strip().split("=")[-1] if os.path.exists(p) else "?"


def validity(d):
    p = os.path.join(d, "validity.txt")
    t = open(p, encoding="utf-8", errors="replace").read().split() if os.path.exists(p) else []
    return t[-1] if t else "?"


def main(dirs):
    cols = ["실행", "OSIV", "유효", "SLO", "사용자p95", "사용자p99", "요청실패%", "세션포기%", "req/s", "커넥션 점유(개)", "빌림/s",
            "빌림당 점유(ms)", "Hikari대기평균", "Hikari대기최대", "획득p99", "Tomcat바쁨", "앱CPU%", "DB CPU%", "PC CPU성능%"]
    print("| " + " | ".join(cols) + " |")
    print("|" + "---|" * len(cols))
    for d in dirs:
        r = S.Run(d)
        a, b = r.t0 + S.FIXED_SKIP, r.end - 5
        m = r.window(a, b)
        w = f"{b - a}s"
        held = S.q(f"increase(hikaricp_connections_usage_seconds_sum[{w}])", b) / (b - a)
        borrows = S.q(f"increase(hikaricp_connections_usage_seconds_count[{w}])", b) / (b - a)
        per = 1000 * held / borrows if borrows else float("nan")
        row = [r.name, osiv(d), validity(d), m["SLO"], m["사용자p95"], m["사용자p99"], m["요청실패%"], m["세션포기%(시작기준)"], m["req/s"],
               held, borrows, per, m["Hikari대기평균"], m["Hikari대기최대"], m["획득p99"], m["Tomcat바쁨"], m["앱CPU%"], m["DB CPU%"],
               m["PC CPU성능%"]]
        print("| " + " | ".join(S.fmt(v) if not isinstance(v, str) else v for v in row) + " |")


main(sys.argv[1:])
