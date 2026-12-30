"""스레드 덤프(app.log)에서 Hikari 커넥션을 기다리는 스레드를 경로별로 나눈다 (#221, 186-experiment-log 15-31절).
    python loadtest/analysis/dump_paths.py <run 폴더...>

경로(스택 문자열로, 위에서부터 먼저 맞는 것):
  markFailed  — 스택에 'markFailed' (AI 작업 제출 거부 뒤 실패 처리, 15-23)
  trigger     — 스택에 'ProfileBudgetPlanTrigger' (프로필 저장 뒤 예산 산출 트리거, 15-19)
  afterCommit — 위 둘이 아니고 스택에 'triggerAfterCommit' 또는 'triggerAfterCompletion' (다른 커밋 직후 단계)
  plain       — 그 밖(첫 커넥션을 기다리는 일반 요청)
앞의 셋은 커넥션을 쥔 채 두 번째를 기다릴 수 있는 경로이고, plain은 그 결과로 줄 선 요청이다.
덤프 분리는 dump.py와 같다."""
import pathlib, re, sys



def dumps(text):  # dump.py와 같다(그 파일은 가져오면 바로 실행돼서 복사했다)
    parts = re.split(r'\n(?=Full thread dump)', text)
    return [p.split('\nJNI global refs')[0] for p in parts if p.startswith('Full thread dump')]


def threads(dump):
    return re.split(r'\n\n(?="[^"\n]+" )', dump)


PATHS = ("markFailed", "trigger", "afterCommit", "plain")


def classify(stack):
    if "markFailed" in stack:
        return "markFailed"
    if "ProfileBudgetPlanTrigger" in stack:
        return "trigger"
    if "triggerAfterCommit" in stack or "triggerAfterCompletion" in stack:
        return "afterCommit"
    return "plain"


def summarize(text):
    rows = []
    for dp in dumps(text):
        c = dict.fromkeys(PATHS, 0)
        for t in threads(dp):
            if "HikariPool.getConnection" in t:
                c[classify(t)] += 1
        rows.append(c)
    return rows


def verdict(rows):
    """덤프 5회 중 3회 이상에서 가장 많은 쥔-채-기다림 경로(대기 5 이상). 없으면 '미분류'."""
    wins = {}
    for c in rows:
        held = {p: c[p] for p in PATHS[:3]}
        p, n = max(held.items(), key=lambda kv: kv[1])
        if n >= 5:
            wins[p] = wins.get(p, 0) + 1
    best = max(wins.items(), key=lambda kv: kv[1], default=(None, 0))
    return best[0] if best[1] >= 3 else "미분류"


if __name__ == "__main__":
    for d in sys.argv[1:]:
        p = pathlib.Path(d) / "app.log"
        if not p.exists():
            print(d, "app.log 없음")
            continue
        rows = summarize(p.read_text(encoding="utf-8", errors="replace"))
        cells = " / ".join("·".join(str(c[k]) for k in PATHS) for c in rows)
        print(f"{pathlib.Path(d).name}: 덤프 {len(rows)}회 (markFailed·trigger·afterCommit·plain) = {cells} → 경로 {verdict(rows)}")
