package com.planus.backend.domain.user.service;

import com.planus.backend.domain.aifeedback.repository.ExpenseRepository;
import com.planus.backend.domain.user.converter.UserConverter;
import com.planus.backend.domain.user.dto.SavingsStatusResponse;
import com.planus.backend.domain.user.dto.SavingsStatusResponse.MonthlyRecord;
import com.planus.backend.domain.user.dto.UserProfileGetResponse;
import com.planus.backend.domain.user.dto.UserProfileRequest;
import com.planus.backend.domain.user.dto.UserProfileResponse;
import com.planus.backend.domain.user.dto.UserProfileUpdateResponse;
import com.planus.backend.domain.user.entity.UserAccount;
import com.planus.backend.domain.user.event.ProfileSavedEvent;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import com.planus.backend.global.apiPayload.code.GeneralErrorCode;
import com.planus.backend.global.apiPayload.exception.GeneralException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 사용자 프로필 비즈니스 로직. */
@Service
public class UserService {

    private final UserAccountRepository userAccountRepository;
    private final ExpenseRepository expenseRepository;
    private final Clock clock;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate transactionTemplate;

    public UserService(
            UserAccountRepository userAccountRepository,
            ExpenseRepository expenseRepository,
            Clock clock,
            ApplicationEventPublisher eventPublisher,
            PlatformTransactionManager transactionManager) {
        this.userAccountRepository = userAccountRepository;
        this.expenseRepository = expenseRepository;
        this.clock = clock;
        this.eventPublisher = eventPublisher;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 사용자 프로필을 저장하고 가용예산을 반환한다. 커밋 후 AI 예산 산출을 자동으로 요청한다(시작은 보장하지 않음).
     *
     * @param userId  JWT 필터가 주입한 사용자 ID
     * @param request 프로필 요청 DTO
     * @return 저장된 사용자 정보 및 가용예산
     */
    public UserProfileResponse saveProfile(Long userId, UserProfileRequest request) {
        UserProfileResponse response = transactionTemplate.execute(status -> {
            UserAccount user = applyProfile(userId, request);
            return UserConverter.toProfileResponse(user);
        });
        publishProfileSaved(userId);
        return response;
    }

    /**
     * 사용자 프로필을 수정한다. 커밋 후 AI 예산 재산출을 자동으로 요청한다(시작은 보장하지 않음).
     *
     * @param userId  JWT 필터가 주입한 사용자 ID
     * @param request 수정할 프로필 요청 DTO
     * @return 수정된 가용예산 및 수정일시
     */
    public UserProfileUpdateResponse updateProfile(Long userId, UserProfileRequest request) {
        UserProfileUpdateResponse response = transactionTemplate.execute(status -> {
            UserAccount user = applyProfile(userId, request);
            return UserConverter.toProfileUpdateResponse(user);
        });
        publishProfileSaved(userId);
        return response;
    }

    private UserAccount applyProfile(Long userId, UserProfileRequest request) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.NOT_FOUND));
        user.updateProfile(
                request.age(),
                request.gender(),
                request.monthlyIncome(),
                request.monthlyFixedExpenses(),
                request.monthlySavingsGoal(),
                request.employmentStatus(),
                request.homeOwnership(),
                request.selfIntroduction());
        return user;
    }

    /**
     * 예산 산출 트리거(ProfileBudgetPlanTrigger) 이벤트를 트랜잭션이 끝난 뒤에 게시한다 (#188).
     *
     * <p>트랜잭션 안에서 게시하면 리스너가 커밋 직후(AFTER_COMMIT) 실행된다. 그 시점에는 프로필 트랜잭션의 커넥션이 아직
     * 풀리지 않아(open-in-view면 요청 끝까지 쥔다) 트리거의 {@code REQUIRES_NEW}가 두 번째 커넥션을 잡는다. 프로필 저장이 풀
     * 크기만큼 동시에 오면 서로 두 번째 커넥션을 기다리는 풀 교착이 된다(탐색 부하 중 스레드 덤프로 확인). 트랜잭션이 끝난 뒤
     * 게시하면 트리거는 같은 요청의 커넥션 하나로 처리된다. 바깥 트랜잭션 안에서 불리면 리스너는 그 트랜잭션의 커밋 뒤에 실행된다.
     */
    private void publishProfileSaved(Long userId) {
        eventPublisher.publishEvent(new ProfileSavedEvent(userId));
    }

    /**
     * FCM 디바이스 토큰을 갱신한다.
     *
     * @param userId   JWT 필터가 주입한 사용자 ID
     * @param fcmToken FCM 디바이스 토큰
     */
    @Transactional
    public void updateFcmToken(Long userId, String fcmToken) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.NOT_FOUND));
        user.updateFcmToken(fcmToken);
    }

    /**
     * 사용자 프로필을 조회한다.
     *
     * @param userId JWT 필터가 주입한 사용자 ID
     * @return 사용자 프로필 전체 정보
     */
    @Transactional(readOnly = true)
    public UserProfileGetResponse getProfile(Long userId) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.NOT_FOUND));

        return UserConverter.toProfileGetResponse(user);
    }

    /**
     * 앱 사용 시점(회원가입)부터 현재까지의 저축현황을 조회한다.
     *
     * <p>월별 저축액 = (프로필 월소득 + 추가수입) - (프로필 고정지출 + 변동지출)
     *
     * @param userId JWT 필터가 주입한 사용자 ID
     * @return 총 저축 금액 및 월별 저축 기록
     */
    @Transactional(readOnly = true)
    public SavingsStatusResponse getSavingsStatus(Long userId) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new GeneralException(GeneralErrorCode.NOT_FOUND));

        YearMonth startMonth = YearMonth.from(user.getCreatedAt());
        YearMonth currentMonth = YearMonth.now(clock);

        LocalDateTime from = startMonth.atDay(1).atStartOfDay();
        LocalDateTime to = currentMonth.atEndOfMonth().atTime(LocalTime.MAX);

        // 월별 지출·수입 합계를 한 번에 조회
        Map<String, Long> expenseByMonth = toMonthMap(expenseRepository.sumExpensesGroupByMonth(userId, from, to));
        Map<String, Long> incomeByMonth = toMonthMap(expenseRepository.sumIncomeGroupByMonth(userId, from, to));

        long monthlyIncome = user.getMonthlyIncome();
        long fixedExpense = user.totalFixedExpenses();

        List<MonthlyRecord> records = new ArrayList<>();
        long totalSavings = 0;

        for (YearMonth ym = startMonth; !ym.isAfter(currentMonth); ym = ym.plusMonths(1)) {
            String key = ym.toString();
            long additionalIncome = incomeByMonth.getOrDefault(key, 0L);
            long variableExpense = expenseByMonth.getOrDefault(key, 0L);

            long savings = (monthlyIncome + additionalIncome) - (fixedExpense + variableExpense);
            totalSavings += savings;
            records.add(new MonthlyRecord(key, savings));
        }

        return new SavingsStatusResponse(totalSavings, records);
    }

    private Map<String, Long> toMonthMap(List<Object[]> rows) {
        Map<String, Long> map = new HashMap<>();
        for (Object[] row : rows) {
            int year = ((Number) row[0]).intValue();
            int month = ((Number) row[1]).intValue();
            long amount = ((Number) row[2]).longValue();
            map.put(YearMonth.of(year, month).toString(), amount);
        }
        return map;
    }
}
