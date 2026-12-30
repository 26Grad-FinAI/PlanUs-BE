package com.planus.backend.domain.aifeedback.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.planus.backend.TestcontainersConfig;
import com.planus.backend.domain.aifeedback.entity.AiFeedback;
import com.planus.backend.domain.aifeedback.entity.Budget;
import com.planus.backend.domain.aifeedback.entity.BudgetCategory;
import com.planus.backend.domain.aifeedback.repository.AiFeedbackRepository;
import com.planus.backend.domain.aifeedback.repository.BudgetCategoryRepository;
import com.planus.backend.domain.aifeedback.repository.BudgetRepository;
import com.planus.backend.domain.user.entity.UserAccount;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 같은 사용자·같은 주의 주간 피드백 생성이 동시에 두 번 돌 때 (#187). 배치가 도는 중에 개발용 수동 실행(AiFeedbackDevController)이 같은 서비스를 부르면
 * 서버가 한 대여도 겹칠 수 있다(배치의 중복 실행 방지 플래그는 스케줄러 안에만 있다). 실제 PostgreSQL로 확인한다.
 *
 * <p>"이미 있는지 조회 → 렌더링 → 저장" 중 렌더링에서 두 실행이 서로를 기다리게 해, 둘 다 첫 조회를 통과하게 한다. 그래도 한 건만 남는 것은 저장 트랜잭션 안에서 다시
 * 조회하기 때문이다. 그 재확인을 지우면 이 테스트가 두 건으로 실패하는 것을 확인했다(2026-12-30). 남은 틈은 트랜잭션 안의 조회와 저장 사이(밀리초)뿐이며, 유일 제약이
 * 없어 그 틈은 막지 못한다. 겹치면 LLM 호출과 피드백 생성 이벤트는 두 번 일어난다.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ActiveProfiles("test")
class WeeklyFeedbackDuplicateIntegrationTest {

    private static final LocalDate WEEK_END = LocalDate.of(2026, 11, 15); // 일요일

    @Autowired
    private AiFeedbackService service;

    @Autowired
    private AiFeedbackQueryService queryService;

    @Autowired
    private UserAccountRepository userRepo;

    @Autowired
    private BudgetRepository budgetRepo;

    @Autowired
    private BudgetCategoryRepository budgetCatRepo;

    @Autowired
    private AiFeedbackRepository feedbackRepo;

    @MockitoSpyBean
    private com.planus.backend.domain.aifeedback.llm.FeedbackRenderer renderer;

    @Autowired
    private com.planus.backend.domain.aifeedback.repository.UserProfileRepository profileRepo;

    private final java.util.concurrent.atomic.AtomicInteger renders = new java.util.concurrent.atomic.AtomicInteger();
    private final List<String> results = Collections.synchronizedList(new ArrayList<>());

    private Long user;
    private Long budget;

    @BeforeEach
    void setUp() {
        user = userRepo.save(UserAccount.builder()
                        .email("dup-" + System.nanoTime() + "@test.com")
                        .password("pw")
                        .build())
                .getId();
        budget = budgetRepo
                .save(Budget.builder()
                        .userId(user)
                        .yearMonth(WEEK_END.withDayOfMonth(1))
                        .totalBudget(600_000)
                        .build())
                .getId();
        budgetCatRepo.save(BudgetCategory.builder()
                .budgetId(budget)
                .categoryId(1)
                .amount(300_000)
                .build());
    }

    @AfterEach
    void tearDown() {
        feedbackRepo.deleteAll(feedbackRepo.findByUserIdAndPeriodTypeOrderByPeriodStartDesc(user, "WEEKLY"));
        budgetCatRepo.deleteAll(budgetCatRepo.findByBudgetId(budget));
        budgetRepo.deleteById(budget);
        profileRepo.findByUserId(user).ifPresent(profileRepo::delete);
        userRepo.deleteById(user);
    }

    @Test
    @DisplayName("동시에 두 번 생성해 둘 다 렌더링까지 가도 같은 주 피드백은 한 건이고, 그 주 조회가 실패하지 않는다")
    void concurrentGeneration_singleRow() throws Exception {
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        doAnswer(inv -> {
                    renders.incrementAndGet();
                    // 두 실행이 모두 "없음"을 본 뒤에 저장 단계로 간다. 한쪽만 오는 경우를 대비해 시간 제한을 둔다
                    try {
                        bothChecked.await(10, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    }
                    return inv.callRealMethod();
                })
                .when(renderer)
                .render(any());

        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread t = new Thread(() -> {
                try {
                    results.add(String.valueOf(
                            service.generateWeekly(user, WEEK_END).map(AiFeedback::getId)));
                } catch (Throwable e) {
                    errors.add(e);
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) t.join(30_000);

        assertThat(errors).as("두 실행 모두 예외 없이 끝나야 한다").isEmpty();
        assertThat(feedbackRepo.findByUserIdAndPeriodTypeOrderByPeriodStartDesc(user, "WEEKLY"))
                .as("같은 주 피드백 행 수")
                .hasSize(1);
        assertThat(queryService.getWeekly(user, WEEK_END).exists()).isTrue();
        // 빈 조건이 아님: 두 실행 모두 첫 존재 확인을 통과해 렌더링까지 갔다. 그래도 한 건인 것은 저장 트랜잭션 안에서 다시 확인하기 때문이다
        assertThat(renders.get()).isEqualTo(2);
        assertThat(results).hasSize(2).containsOnly(results.get(0));
    }
}
