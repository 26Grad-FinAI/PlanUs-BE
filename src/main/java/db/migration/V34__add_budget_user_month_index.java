package db.migration;

import com.planus.backend.global.config.flyway.ConcurrentIndexMigration;
import java.sql.Statement;

/**
 * budget (user_id, year_month) 인덱스 (#189).
 *
 * <p>부하 테스트(#186)에서 {@code BudgetRepository.findByUserIdAndYearMonth}가 DB 실행 시간의 약 90%를 차지했다. budget에는 기본
 * 키 말고 인덱스가 없어 매번 전체를 훑었다(사용자 5,000명·12개월 6만 행에서 건당 7~12ms). 홈 요약·월간 리포트·소비 통계가 모두 이
 * 조회를 부른다.
 *
 * <p>유일 인덱스가 아닌 일반 인덱스로 둔다. 엔티티에는 유일 제약이 선언돼 있으나 DB에는 없으므로, 유일성 강제는 기존 데이터의 중복 정리가
 * 필요한 별도 변경이다. 이 변경은 조회 성능만 다룬다. 운영 DB 쓰기 차단을 피하려고 CONCURRENTLY로 만든다.
 */
public class V34__add_budget_user_month_index extends ConcurrentIndexMigration {

    @Override
    protected void migrateConcurrently(Statement stmt) throws Exception {
        dropIfInvalid(stmt, "idx_budget_user_month");
        stmt.execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_budget_user_month ON budget (user_id, year_month)");
    }
}
