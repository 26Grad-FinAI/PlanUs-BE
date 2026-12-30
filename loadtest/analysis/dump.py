"""스레드 덤프(app.log)에서 풀 교착의 증거를 센다 (#188 후속 3). 사용: python dump.py <run 폴더...>
덤프마다: Hikari 커넥션을 기다리는 스레드 수, 그 중 REQUIRES_NEW 저장(UserAccountPersister)에서 기다리는 수.
그리고 'Connection is not available' 로그 수.
SIG 환경 변수로 찾을 스택 문자열을 바꾼다(기본 UserAccountPersister, 프로필 트리거는 SIG=ProfileBudgetPlanTrigger)."""
import os, re, sys, pathlib

SIG = os.environ.get('SIG', 'UserAccountPersister')

def dumps(text):
    parts = re.split(r'\n(?=Full thread dump)', text)
    # 덤프는 'JNI global refs' 줄에서 끝난다. 그 뒤의 앱 로그(예외 스택)까지 마지막 스레드로 세지 않게 자른다 (15-20절).
    return [p.split('\nJNI global refs')[0] for p in parts if p.startswith('Full thread dump')]

def threads(dump):
    return re.split(r'\n\n(?="[^"\n]+" )', dump)

for d in sys.argv[1:]:
    p = pathlib.Path(d) / 'app.log'
    if not p.exists():
        print(d, 'app.log 없음'); continue
    t = p.read_text(encoding='utf-8', errors='replace')
    rows = []
    for dp in dumps(t):
        waiting = [x for x in threads(dp) if 'HikariPool.getConnection' in x]
        nested = [x for x in waiting if SIG in x]
        rows.append((len(waiting), len(nested)))
    timeouts = len(re.findall(r'Connection is not available, request timed out', t))
    print(f'{pathlib.Path(d).name}: 덤프 {len(rows)}회, (Hikari 대기, 그 중 {SIG}) = {rows}, 커넥션 타임아웃 로그 {timeouts}건')
