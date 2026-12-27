package com.planus.backend.domain.aibudget.event;

import com.planus.backend.domain.aibudget.service.BudgetPlanService;
import com.planus.backend.domain.user.event.ProfileSavedEvent;
import com.planus.backend.global.apiPayload.exception.GeneralException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 프로필 저장·수정 후 AI 예산 산출을 자동으로 시작한다.
 *
 * <p>{@code AFTER_COMMIT} 단계에서 실행한다. {@code triggerBudgetPlan}은 요청을 별도 트랜잭션으로 만들어서, 프로필 트랜잭션이 커밋되기 전에
 * 부르면 바뀐 프로필을 읽지 못한다. 트리거가 실패해도 프로필 저장 결과에는 영향을 주지 않는다.
 *
 * <p>{@code UserService}는 이벤트를 트랜잭션이 끝난 뒤에 게시한다. 이때는 활성 트랜잭션이 없어 {@code fallbackExecution}으로
 * 바로 실행된다. 커밋 직후 단계에서 부르면 프로필 트랜잭션의 커넥션을 쥔 채 두 번째 커넥션을 잡아 풀 교착이 생긴다 (#188).
 */
@Component
public class ProfileBudgetPlanTrigger {

    private static final Logger log = LoggerFactory.getLogger(ProfileBudgetPlanTrigger.class);

    private final BudgetPlanService budgetPlanService;

    public ProfileBudgetPlanTrigger(BudgetPlanService budgetPlanService) {
        this.budgetPlanService = budgetPlanService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onProfileSaved(ProfileSavedEvent event) {
        try {
            budgetPlanService.triggerBudgetPlan(event.userId());
            log.info("프로필 저장 후 예산 산출 트리거 userId={}", event.userId());
        } catch (GeneralException e) {
            // 이미 진행 중(BUDGET_PLAN_IN_PROGRESS) 등 — 프로필 저장은 이미 끝났으므로 로그만 남긴다
            log.warn("프로필 저장 후 예산 산출 트리거 생략 userId={}: {}", event.userId(), e.getMessage());
        } catch (Exception e) {
            log.error("프로필 저장 후 예산 산출 트리거 실패 userId={}", event.userId(), e);
        }
    }
}
