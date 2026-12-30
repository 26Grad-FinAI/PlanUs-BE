"""#188 장애 주입 실행 요약 (186-experiment-log 15절). 실행마다: 무관한 API SLO(stages.py fixed와 같은 창),
Tomcat 바쁨·Hikari active/pending 최대, Tomcat 200 첫 도달 시각(장애 시작 기준), 장애 호출 지연, 가짜 서버 max_inflight.
    python loadtest/analysis/fault.py loadtest/results/ab-fault-*
"""
import json, os, sys
sys.path.insert(0, os.path.dirname(__file__))
import stages as S

FAULT_START = 60


def series(expr, a, b):
    r = S._get("query_range", {"query": expr, "start": a, "end": b, "step": 5})
    return [(float(t), S._f(v)) for t, v in (r[0]["values"] if r else [])]


def main(dirs):
    print("| 실행 | 무관 p99(ms) | 요청실패% | SLO | Tomcat최대 | Tomcat200 첫 도달(s) | Hikari active최대 | Hikari pending최대 | 장애호출 p50(ms) | 장애호출 p95(ms) | stub max_inflight | 서버 응답(장애 구간) |")
    print("|---|---|---|---|---|---|---|---|---|---|---|---|")
    for d in dirs:
        r = S.Run(d)
        w = r.window(r.t0 + S.FIXED_SKIP, r.end - 5)
        a, b = r.t0 + FAULT_START, r.end
        tom = series(f"tomcat_threads_busy_threads{{{S.TOMCAT}}}", a, b)
        act = series("hikaricp_connections_active", a, b)
        pen = series("hikaricp_connections_pending", a, b)
        first200 = next((int(t - a) for t, v in tom if v >= 200), None)
        km = json.load(open(os.path.join(d, "k6-summary.json"), encoding="utf-8"))["metrics"]
        params = open(os.path.join(d, "params.txt")).read()
        tgt = ("fault_kakao_login" if "fault=kakao" in params else "fault_mail_reset" if "fault=mail" in params
               else "fault_profile_update" if "fault=profile" in params else "fault_ai_health")
        fk = km.get("http_req_duration{name:%s}" % tgt, {})
        fv = fk.get("values", fk)
        try:
            st = json.load(open(os.path.join(d, "stub-stats.json")))["max_inflight"]
        except Exception:
            st = "-"
        uri = {"fault_kakao_login": "oauth2/kakao", "fault_mail_reset": "password-reset/send",
               "fault_profile_update": "me/profile"}.get(tgt, "budget-plan/health")
        sc = S._get("query", {"query": f'sum by (status) (increase(http_server_requests_seconds_count{{uri=~".*{uri}"}}[{b - a}s]))', "time": b})
        codes = " ".join(f"{x['metric'].get('status')}:{round(float(x['value'][1]))}" for x in sc if float(x['value'][1]) >= 0.5)
        print(f"| {r.name} | {w['사용자p99']:.0f} | {w['요청실패%']:.1f} | {w['SLO']} | {max(v for _, v in tom):.0f} | "
              f"{first200 if first200 is not None else '-'} | {max(v for _, v in act):.0f} | {max(v for _, v in pen):.0f} | "
              f"{fv.get('med', float('nan')):.0f} | {fv.get('p(95)', float('nan')):.0f} | {st} | {codes} |")


main(sys.argv[1:])
