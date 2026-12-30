package com.planus.backend.domain.aibudget.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.planus.backend.TestcontainersConfig;
import com.planus.backend.domain.user.entity.UserAccount;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * AI 작업 대기열이 가득 차 제출이 거부될 때의 트리거 경로를 실제 트랜잭션으로 검증한다 (#188 풀 교착).
 *
 * <p>AI 작업 실행기를 항상 거부하는 모의 객체로 바꾼다. 제출 시점에 활성 트랜잭션이 남아 있으면(커밋 직후 단계에서 제출)
 * 거부 처리의 {@code markFailed}({@code REQUIRES_NEW})가 커넥션을 쥔 채 두 번째 커넥션을 잡는다.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ActiveProfiles("test")
class BudgetPlanTriggerRejectionIntegrationTest {

    @MockitoBean(name = "aiBudgetExecutor")
    private Executor aiBudgetExecutor;

    @Autowired
    private BudgetPlanService budgetPlanService;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long userId;

    @BeforeEach
    void setUp() {
        UserAccount user = UserAccount.builder()
                .email("trigger-reject-it@planus.com")
                .password("encoded-password")
                .nickname("거부")
                .build();
        user.updateProfile(30, "MALE", 3_000_000L, List.of(), 500_000L, true, false, null);
        userId = userAccountRepository.save(user).getId();
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM budget_plan_request WHERE user_id = ?", userId);
        userAccountRepository.deleteAll();
    }

    @Test
    @DisplayName("작업 제출이 거부되면 활성 트랜잭션 없이 제출·실패 처리하고, 요청은 FAILED로 남는다")
    void rejected_submitsWithoutActiveTransactionAndMarksFailed() {
        AtomicReference<Boolean> txActiveAtSubmit = new AtomicReference<>();
        doAnswer(inv -> {
                    txActiveAtSubmit.set(TransactionSynchronizationManager.isActualTransactionActive());
                    throw new RejectedExecutionException("queue full");
                })
                .when(aiBudgetExecutor)
                .execute(any());

        budgetPlanService.triggerBudgetPlan(userId);

        assertThat(txActiveAtSubmit.get()).isFalse();
        String status = jdbcTemplate.queryForObject(
                "SELECT status FROM budget_plan_request WHERE user_id = ? AND year_month = ?",
                String.class,
                userId,
                LocalDate.now().withDayOfMonth(1));
        assertThat(status).isEqualTo("FAILED");
    }
}
