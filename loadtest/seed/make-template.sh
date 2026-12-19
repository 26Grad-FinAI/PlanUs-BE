#!/usr/bin/env bash
# 정리된 상태의 DB를 템플릿으로 고정한다 (#186). 실행마다 run.sh 가 이 템플릿으로 DB를 되돌린다.
#   bash loadtest/seed/make-template.sh [템플릿 이름]     (기본 planus_template = 기준선)
# 코드 버전마다(마이그레이션이 바뀌면) 따로 만든다(0-2). 예: 인덱스를 더하는 개선이면
#   1) 기준선 템플릿으로 planus 를 되돌리고 2) 새 코드의 앱을 띄워 Flyway 가 마이그레이션을 적용하게 한 뒤
#   3) 이 스크립트로 planus_template_<이름> 을 만든다. 그래야 인덱스 생성이 측정 직전 앱 기동에 섞이지 않고,
#   VACUUM·CHECKPOINT 상태도 기준선과 같은 절차를 거친다.
#  - VACUUM (ANALYZE): 대량 적재·인덱스 생성 직후의 autovacuum·hint bit 쓰기가 측정과 겹치지 않게 미리 끝낸다
#  - CHECKPOINT: 더러운 페이지를 미리 디스크에 쓴다
#  - 데이터 MD5: 템플릿끼리 데이터가 같다는(바뀐 것은 스키마뿐이라는) 증거. <템플릿>-md5.txt 로 남긴다
set -euo pipefail
NAME="${1:-planus_template}"
C="docker compose -f loadtest/docker-compose.yml"
P="$C exec -T db psql -U planus -v ON_ERROR_STOP=1"
$P -d planus -c "VACUUM (ANALYZE)" -c "CHECKPOINT"
mkdir -p loadtest/results
$P -d planus -At -c "
  SELECT 'user', md5(string_agg(id || email || coalesce(monthly_income::text,''), ',' ORDER BY id)) FROM \"user\"
  UNION ALL SELECT 'expense', md5(string_agg(id || ':' || user_id || ':' || category_id || ':' || amount || ':' || expense_date || ':' || type, ',' ORDER BY id)) FROM expense
  UNION ALL SELECT 'budget', md5(string_agg(id || ':' || user_id || ':' || year_month || ':' || total_budget, ',' ORDER BY id)) FROM budget
  UNION ALL SELECT 'budget_category', md5(string_agg(budget_id || ':' || category_id || ':' || amount, ',' ORDER BY budget_id, category_id)) FROM budget_category
  UNION ALL SELECT 'flyway', max(version) FROM flyway_schema_history WHERE success" | tee "loadtest/results/$NAME-md5.txt"
$C stop app
$P -d postgres -c "DROP DATABASE IF EXISTS $NAME" -c "CREATE DATABASE $NAME TEMPLATE planus"
$C start app
echo "템플릿 $NAME 생성 완료"
