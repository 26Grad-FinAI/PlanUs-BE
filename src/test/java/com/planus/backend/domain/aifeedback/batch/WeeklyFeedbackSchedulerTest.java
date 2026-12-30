package com.planus.backend.domain.aifeedback.batch;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.planus.backend.domain.aifeedback.llm.LlmClient;
import com.planus.backend.domain.aifeedback.service.AiFeedbackService;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class WeeklyFeedbackSchedulerTest {

    private final UserAccountRepository userRepo = mock(UserAccountRepository.class);
    private final AiFeedbackService service = mock(AiFeedbackService.class);

    @SuppressWarnings("unchecked")
    private WeeklyFeedbackScheduler scheduler() {
        ObjectProvider<LlmClient> llm = mock(ObjectProvider.class);
        when(llm.getIfAvailable()).thenReturn(null);
        Clock clock = Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneId.of("Asia/Seoul"));
        when(userRepo.findAllIds()).thenReturn(List.of(1L, 2L));
        when(service.generateWeekly(anyLong(), eq(LocalDate.of(2026, 11, 29)), anyBoolean()))
                .thenReturn(Optional.empty());
        return new WeeklyFeedbackScheduler(userRepo, service, clock, llm);
    }

    @Test
    @DisplayName("정기 실행은 직전 일요일을 force 없이 돌린다")
    void scheduledRunUsesPreviousSundayWithoutForce() {
        scheduler().runWeekly();
        verify(service).generateWeekly(1L, LocalDate.of(2026, 11, 29), false);
        verify(service).generateWeekly(2L, LocalDate.of(2026, 11, 29), false);
    }

    @Test
    @DisplayName("주 종료일과 force를 정해 돌리면 그대로 서비스에 전달한다")
    void manualRunPassesWeekEndAndForce() {
        scheduler().runWeekly(LocalDate.of(2026, 11, 29), true);
        verify(service).generateWeekly(1L, LocalDate.of(2026, 11, 29), true);
        verify(service, never()).generateWeekly(1L, LocalDate.of(2026, 11, 29), false);
    }
}
