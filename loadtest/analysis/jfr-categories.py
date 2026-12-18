"""JFR 녹화의 jdk.ExecutionSample 을 범주별로 집계한다 (#193, 186-experiment-log 14-5·14-6).

    jfr print --events jdk.ExecutionSample --stack-depth 64 rec.jfr > exec.txt
    python loadtest/analysis/jfr-categories.py exec.txt <시작 epoch> <끝 epoch> [앞부분 제외 초=60]

두 가지로 센다.
- 포함(inclusive): 스택에 그 패키지가 한 번이라도 있으면 센다. Tomcat·Spring MVC·보안 필터처럼 요청 전체를 감싸는 패키지는 아래 일이 모두 들어와 부풀려진다. 감싸는 패키지의 비용으로 읽으면 안 된다.
- 가장 가까운 작업(nearest): 스택 맨 위(리프)부터 처음 만나는 '실제 일을 하는' 패키지 하나에만 센다.
한계: JFR 기본 스택 깊이 64 때문에 Hibernate 내부에서 깊이가 끝나면 앱 코드(com.planus) 호출자를 알 수 없다. 샘플러가 CPU 한도 안에서 밀려 샘플 수가 적다(오차는 샘플 수로 따로 본다).
"""
import collections
import datetime
import re
import sys

TZ = datetime.timezone(datetime.timedelta(hours=9))
INCL = {"Hibernate": ("org.hibernate",), "PG JDBC": ("org.postgresql",), "Hikari": ("com.zaxxer.hikari",), "Jackson": ("com.fasterxml.jackson",),
        "보안·JWT 포함": ("org.springframework.security", "io.jsonwebtoken"), "Micrometer": ("io.micrometer",),
        "Tomcat": ("org.apache.coyote", "org.apache.tomcat", "org.apache.catalina"), "Spring MVC": ("org.springframework.web",), "앱 코드": ("com.planus",)}
NEAR = [("Hibernate", "org.hibernate"), ("PG JDBC", "org.postgresql"), ("Hikari", "com.zaxxer.hikari"), ("Jackson", "com.fasterxml.jackson"),
        ("JWT 라이브러리", "io.jsonwebtoken"), ("보안 crypto", "org.springframework.security.crypto"), ("Micrometer", "io.micrometer"),
        ("앱 코드", "com.planus"), ("Spring Data", "org.springframework.data"), ("Spring 트랜잭션", "org.springframework.transaction"),
        ("Spring AOP", "org.springframework.aop"), ("Spring MVC·웹", "org.springframework.web"), ("Spring Security 필터", "org.springframework.security"),
        ("Tomcat 등", "org.apache")]


def main(path, t0, t1, skip=60):
    st = datetime.datetime.fromtimestamp(t0, TZ)
    a = st + datetime.timedelta(seconds=skip)
    en = datetime.datetime.fromtimestamp(t1, TZ)
    incl, near, n = collections.Counter(), collections.Counter(), 0
    for b in open(path, encoding="utf-8").read().split("jdk.ExecutionSample {")[1:]:
        m = re.search(r"startTime = (\d+):(\d+):(\d+)\.", b)
        t = datetime.datetime.combine(st.date(), datetime.time(*map(int, m.groups())), TZ)
        if not (a <= t <= en):
            continue
        fr = re.findall(r"^\s{4}(\S.*)$", b.split("stackTrace = [")[1].split("]")[0], re.M)
        n += 1
        for c, ps in INCL.items():
            if any(f.startswith(ps) for f in fr):
                incl[c] += 1
        c = next((c for f in fr for c, p in NEAR if f.startswith(p)), "JDK 기타(리프만)")
        near[c] += 1
    print(f"샘플 {n}개 (95% 오차 약 ±{1.96 * (0.25 / n) ** 0.5 * 100:.1f}%p, 비율 50% 기준)\n\n## 포함 비율 (감싸는 패키지는 부풀려짐)")
    for c, v in incl.most_common():
        print(f"- {c}: {v / n * 100:.1f}%")
    print("\n## 가장 가까운 작업")
    for c, v in near.most_common():
        print(f"- {c}: {v / n * 100:.1f}%")


if __name__ == "__main__":
    main(sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]) if len(sys.argv) > 4 else 60)
