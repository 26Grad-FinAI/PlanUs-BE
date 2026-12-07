#!/usr/bin/env bash
# 합성 데이터를 넣은 뒤 한 번 실행한다 (#186). 정리된 상태의 DB를 템플릿으로 남겨 두고,
# 실행마다 run.sh 가 이 템플릿으로 DB를 되돌린다 (지출 등록이 실행마다 행을 더하므로).
#  - VACUUM (ANALYZE): 대량 적재 직후의 autovacuum·hint bit 쓰기가 측정과 겹치지 않게 미리 끝낸다
#  - CHECKPOINT: 더러운 페이지를 미리 디스크에 쓴다
set -euo pipefail
C="docker compose -f loadtest/docker-compose.yml"
$C exec -T db psql -U planus -d planus -v ON_ERROR_STOP=1 -c "VACUUM (ANALYZE)" -c "CHECKPOINT"
$C stop app
$C exec -T db psql -U planus -d postgres -v ON_ERROR_STOP=1 \
  -c "DROP DATABASE IF EXISTS planus_template" \
  -c "CREATE DATABASE planus_template TEMPLATE planus"
$C start app
echo "템플릿 planus_template 생성 완료"
