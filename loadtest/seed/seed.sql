-- 부하 테스트 합성 데이터 (#186). 앱이 Flyway 마이그레이션을 끝낸 뒤 실행한다.
--   psql -v users=5000 -v months=12 -v asof=2026-12-06 -f seed.sql
-- 같은 값이면 매번 같은 데이터가 나오도록 setseed로 난수를 고정하고, 기준일(asof)을 인자로 받는다.
-- (기준일을 now()로 두면 실행한 날에 따라 '이번 달' 데이터 양이 달라진다 — T16)
-- k6도 같은 기준일(ASOF)로 '이번 달'을 정한다.
--
-- 분포 가정 (문서 docs/performance/baseline.md 에도 기록)
--  - 사용자: :users 명, 모두 이메일 가입·프로필 완료, 비밀번호 'Loadtest1!'
--  - 지출: 사용자마다 월 기록 습관이 다르다. 월 평균 기록 수를 30~120건(균등)에서 뽑고, 달마다 ±20% 흔든다.
--          → 평균 약 75건/월(하루 2~3건). 기간은 이번 달 포함 최근 :months 개월.
--  - 금액: 카테고리별 대표 금액 × 로그정규 흔들림(중앙값 1배, 상위 5% 약 2.7배 이상)
--  - 수입: 월 1회 급여 외 추가 수입 0~2건
--  - 예산: 매월 total_budget + 카테고리 10개 배분
\set ON_ERROR_STOP on
\timing on

SELECT setseed(0.186);
CREATE EXTENSION IF NOT EXISTS pgcrypto;

TRUNCATE budget_category, budget, expense, user_profile, "user" RESTART IDENTITY CASCADE;

-- 1) 사용자 — bcrypt 해시는 한 번만 계산해 모두 같은 값을 쓴다 (가입 비용은 측정 대상이 아님)
WITH pw AS (SELECT crypt('Loadtest1!', gen_salt('bf', 10)) AS h)
INSERT INTO "user" (email, password, nickname, age, gender, monthly_income, monthly_fixed_expenses,
                    monthly_savings_goal, employment_status, home_ownership, family_size, provider)
SELECT format('lt%s@loadtest.planus', g),
       pw.h,
       format('부하%s', g),
       20 + (random() * 15)::int,
       CASE WHEN random() < 0.5 THEN 'MALE' ELSE 'FEMALE' END,
       (2000000 + random() * 3000000)::bigint / 10000 * 10000,
       '[]'::jsonb,
       (random() * 800000)::bigint / 10000 * 10000,
       random() < 0.8,
       random() < 0.2,
       1 + (random() * 3)::int,
       'LOCAL'
FROM generate_series(1, :users) g, pw;

-- 2) 사용자별 월 기록 습관
CREATE TEMP TABLE habit AS
SELECT id AS user_id, 30 + (random() * 90)::int AS per_month FROM "user";

CREATE TEMP TABLE months AS
SELECT (date_trunc('month', :'asof'::timestamp) - make_interval(months => m))::date AS ym, m
FROM generate_series(0, :months - 1) m;

-- 카테고리 1~10 (V17 이후 정의): 비중(누적 구간)과 대표 금액
CREATE TEMP TABLE cat(id int, lo float, hi float, base int);
INSERT INTO cat VALUES
 (7,  0.00, 0.35,  9000),  -- 식대(외식·카페)
 (1,  0.35, 0.50, 25000),  -- 식료품
 (4,  0.50, 0.65,  2500),  -- 교통
 (2,  0.65, 0.73, 45000),  -- 의류신발
 (5,  0.73, 0.83, 20000),  -- 오락문화
 (3,  0.83, 0.88, 20000),  -- 보건
 (9,  0.88, 0.91, 50000),  -- 정보통신
 (6,  0.91, 0.94, 60000),  -- 교육
 (8,  0.94, 0.96, 120000), -- 숙박여행
 (10, 0.96, 1.00, 15000);  -- 기타

-- 3) 지출 — 이번 달은 오늘까지만
INSERT INTO expense (user_id, category_id, type, amount, expense_date, description, emotion)
SELECT x.user_id, c.id, 'EXPENSE',
       greatest(1000, (c.base * exp(0.6 * x.z))::bigint / 100 * 100),
       x.d,
       '부하 테스트 지출',
       (ARRAY['NECESSARY','SATISFIED','IMPULSE','STRESS_RELIEF','REGRET', NULL])[1 + floor(random() * 6)::int]
FROM (
    SELECT h.user_id,
           mo.ym + (random() * (CASE WHEN mo.m = 0 THEN extract(day FROM :'asof'::timestamp) - 1
                                     ELSE extract(day FROM (mo.ym + interval '1 month - 1 day')) - 1 END))::int
                 + make_interval(secs => 8 * 3600 + random() * 15 * 3600) AS d,
           random() AS r,
           sqrt(-2 * ln(greatest(random(), 1e-9))) * cos(2 * pi() * random()) AS z
    FROM habit h
    CROSS JOIN months mo
    CROSS JOIN LATERAL generate_series(1, greatest(1, (h.per_month * (0.8 + random() * 0.4)
                                       * CASE WHEN mo.m = 0 THEN extract(day FROM :'asof'::timestamp) / 30.0 ELSE 1 END)::int)) s
) x
JOIN cat c ON x.r >= c.lo AND x.r < c.hi;

-- 4) 추가 수입 0~2건/월
INSERT INTO expense (user_id, category_id, type, amount, expense_date, description)
SELECT h.user_id, 10, 'INCOME', (50000 + random() * 450000)::bigint / 1000 * 1000,
       mo.ym + (random() * 25)::int + interval '12 hours', '부하 테스트 수입'
FROM habit h CROSS JOIN months mo
-- h.user_id 를 식에 넣어 행마다 다시 계산하게 한다. 바깥 행을 참조하지 않는 LATERAL 은 한 번만 계산돼
-- 모든 사용자·월이 같은 건수가 된다(T16).
CROSS JOIN LATERAL generate_series(1, (random() * 2 + 0 * h.user_id)::int) s;

-- 5) 월 예산과 카테고리 배분
INSERT INTO budget (user_id, year_month, total_budget, is_confirmed)
SELECT u.id, mo.ym, greatest(500000, u.monthly_income - u.monthly_savings_goal), true
FROM "user" u CROSS JOIN months mo;

INSERT INTO budget_category (budget_id, category_id, amount)
SELECT b.id, c.id, (b.total_budget * (c.hi - c.lo))::bigint
FROM budget b CROSS JOIN cat c;

ANALYZE;

SELECT (SELECT count(*) FROM "user") AS users,
       (SELECT count(*) FROM expense WHERE type = 'EXPENSE') AS expenses,
       (SELECT count(*) FROM expense WHERE type = 'INCOME') AS incomes,
       (SELECT count(*) FROM budget) AS budgets,
       (SELECT round(avg(c)) FROM (SELECT count(*) c FROM expense
                                   WHERE type = 'EXPENSE' AND expense_date < date_trunc('month', :'asof'::timestamp)
                                   GROUP BY user_id, date_trunc('month', expense_date)) t) AS avg_per_month;
