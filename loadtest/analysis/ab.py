"""개선 전후를 번갈아 잰 결과를 쌍으로 비교한다 (#189, 186-experiment-log 13절).

    python loadtest/analysis/ab.py [결과 디렉터리 = loadtest/results]

- loadtest/batch-ab.sh 가 만든 `ab-base-<stress|spike>-<n>` 과 `ab-idx-<stress|spike>-<n>` 을 찾아 같은 n 끼리 짝짓는다.
- 판정 규칙은 stages.py(0-4)를 그대로 쓴다. 이 스크립트는 규칙을 새로 정하지 않고 **나란히 놓아 보여주기만 한다.**
- Prometheus(127.0.0.1:9090)가 떠 있어야 한다: docker compose -f loadtest/docker-compose.yml up -d prometheus
- 출력은 마크다운이라 그대로 13절에 옮긴다. 쌍의 비교 열(PC CPU성능%)은 클럭 영향을 눈으로 확인하려는 것이다(12-7).
"""
import csv
import math
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import stages as S  # noqa: E402

NAN = float("nan")


def find(results, variant, kind):
    pat = re.compile(rf"^ab-{variant}-{kind}-(\d+)$")
    found = {}
    for d in sorted(os.listdir(results)):
        m = pat.match(d)
        if m and os.path.exists(os.path.join(results, d, "end.txt")):
            if validity(os.path.join(results, d)) == "INVALID":
                print(f"<!-- {d}: INVALID 이라 제외 -->", file=sys.stderr)
                continue
            found[int(m.group(1))] = os.path.join(results, d)
    return found


def validity(d):
    p = os.path.join(d, "validity.txt")
    if not os.path.exists(p):
        return "?"
    last = open(p, encoding="utf-8", errors="replace").read().split()
    return last[-1] if last else "?"


def budget_query(d):
    """pg-stat-statements.txt 에서 budget 조회의 (DB 시간 비중 %, 건당 평균 ms)"""
    p = os.path.join(d, "pg-stat-statements.txt")
    if not os.path.exists(p):
        return NAN, NAN
    for line in open(p, encoding="utf-8", errors="replace"):
        cells = [c.strip() for c in line.split("|")]
        if len(cells) >= 6 and "from budget" in cells[-1].lower() and "user_id" in cells[-1].lower() and "budget_category" not in cells[-1].lower():
            try:
                return float(cells[3]), float(cells[2])
            except ValueError:
                pass
    return NAN, NAN


def cpu_perf(run):
    v = [r["cpu_perf_pct"] for r in run.krows if r.get("cpu_perf_pct") not in (None, "")]
    return sum(v) / len(v) if v else NAN


def f(v):
    return S.fmt(v)


def compare_stress(results):
    base, idx = find(results, "base", "stress"), find(results, "idx", "stress")
    ns = sorted(set(base) & set(idx))
    if not ns:
        return
    print("## stress — 단계별 SLO 통과 (쌍마다 base | idx)\n")
    runs = {(v, n): S.Run(d) for v, dd in (("base", base), ("idx", idx)) for n, d in dd.items() if n in ns}
    rates = sorted({x for r in runs.values() for x in r.rates})
    res = {k: {} for k in runs}
    for k, r in runs.items():
        for rate, a, b in S.stress_windows(r):
            m = r.window(a, b)
            res[k][rate] = (S.slo_pass(m), m["사용자p95"])
    print("| 단계 | " + " | ".join(f"base-{n} | idx-{n}" for n in ns) + " |")
    print("|---|" + "---|---|" * len(ns))
    for rate in rates:
        cells = []
        for n in ns:
            for v in ("base", "idx"):
                x = res[(v, n)].get(rate)
                cells.append("-" if x is None else ("○" if x[0] else "×") + f" {f(x[1])}ms")
        print(f"| {rate} | " + " | ".join(cells) + " |")
    print("\n| 쌍 | 순서 | base 유효 | idx 유효 | base PC CPU성능% | idx PC CPU성능% | base budget 비중%/ms | idx budget 비중%/ms |")
    print("|---|---|---|---|---|---|---|---|")
    for n in ns:
        rb, ri = runs[("base", n)], runs[("idx", n)]
        order = "base→idx" if rb.start < ri.start else "idx→base"
        bb, bi = budget_query(base[n]), budget_query(idx[n])
        print(f"| {n} | {order} | {validity(base[n])} | {validity(idx[n])} | {f(cpu_perf(rb))} | {f(cpu_perf(ri))} "
              f"| {f(bb[0])} / {f(bb[1])} | {f(bi[0])} / {f(bi[1])} |")
    for v, dd in (("base", base), ("idx", idx)):
        print(f"\n### {v} — 0-4 판정 (stages.py judge)\n")
        S.judge([dd[n] for n in ns])


def compare_spike(results):
    base, idx = find(results, "base", "spike"), find(results, "idx", "spike")
    ns = sorted(set(base) & set(idx))
    if not ns:
        return
    print("\n## spike — 급증(초당 5→200→5세션) 쌍별 비교\n")
    print("| 실행 | 순서 | 유효 | PC CPU성능% | 급증 중 시작 세션 포기% | 급증 요청실패% | 급증 성공 p95 ms | 회복 시간 | 첫 병목 | budget 비중% |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    for n in ns:
        rb, ri = S.Run(base[n]), S.Run(idx[n])
        order = "base→idx" if rb.start < ri.start else "idx→base"
        for v, r, d in (("base", rb, base[n]), ("idx", ri, idx[n])):
            m = r.window(r.t0 + 70, r.t0 + 130)
            rec, lim = S.recovery(r)
            rec_s = f"> {lim}초" if rec is None else f"{rec}초"
            top = S.label(S.bottleneck(r)[0])
            print(f"| {v}-{n} | {order} | {validity(d)} | {f(cpu_perf(r))} | {f(m['세션포기%(시작기준)'])} | {f(m['요청실패%'])} "
                  f"| {f(m['사용자p95'])} | {rec_s} | {top} | {f(budget_query(d)[0])} |")
    for v, dd in (("base", base), ("idx", idx)):
        sel = [dd[n] for n in ns]
        rec = []
        for d in sel:
            r, lim = S.recovery(S.Run(d))
            rec.append(lim + 1 if r is None else r)
        rec.sort()
        print(f"\n- {v} 회복 시간 중앙값 {rec[len(rec) // 2]}초, 범위 {rec[0]}~{rec[-1]}초 (회복 못 하면 꼬리 길이+1로 셈)")


def main():
    results = sys.argv[1] if len(sys.argv) > 1 else os.path.join("loadtest", "results")
    if not (find(results, "base", "stress") or find(results, "base", "spike")):
        sys.exit("ab-base-* 결과가 없다. loadtest/batch-ab.sh 를 먼저 돌린다")
    compare_stress(results)
    compare_spike(results)
    print("\n※ 무효(INVALID) 실행은 판정에서 빼고 다시 잰 뒤 쓴다(0-4). 위 표에 INVALID 가 있으면 이 비교는 확정이 아니다.")


if __name__ == "__main__":
    main()
