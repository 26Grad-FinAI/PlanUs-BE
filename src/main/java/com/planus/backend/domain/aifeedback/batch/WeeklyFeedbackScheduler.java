package com.planus.backend.domain.aifeedback.batch;

import com.planus.backend.domain.aifeedback.llm.LlmBatchHealth;
import com.planus.backend.domain.aifeedback.llm.LlmClient;
import com.planus.backend.domain.aifeedback.service.AiFeedbackService;
import com.planus.backend.domain.user.repository.UserAccountRepository;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** AI-01 주간 배치. 기본 매주 월 09:00. 대상 주 = 직전 주(월~일). */
@Component
public class WeeklyFeedbackScheduler {

    private static final Logger log = LoggerFactory.getLogger(WeeklyFeedbackScheduler.class);

    private final UserAccountRepository userRepo;
    private final AiFeedbackService service;
    private final Clock clock;
    private final ObjectProvider<LlmClient> llm;

    /** 정기 실행과 수동 실행이 겹치지 않게 한다. 겹치면 호출 비용이 두 배가 되고 LLM 통계가 섞인다. */
    private final AtomicBoolean running = new AtomicBoolean();

    /**
     * @param userRepo 사용자 ID 조회 리포지토리
     * @param service  AI 피드백 생성 서비스
     * @param clock    시각 제공 (테스트 시 고정 시계 주입 가능)
     * @param llm      배치 종료 시 LLM 호출 통계를 남기기 위한 클라이언트 (#124)
     */
    public WeeklyFeedbackScheduler(
            UserAccountRepository userRepo, AiFeedbackService service, Clock clock, ObjectProvider<LlmClient> llm) {
        this.userRepo = userRepo;
        this.service = service;
        this.clock = clock;
        this.llm = llm;
    }

    /** 매주 월요일 09:00에 전체 사용자 대상 주간 피드백을 생성한다. 실패한 사용자는 로그 경고 후 건너뛴다. */
    @Scheduled(cron = "${planus.ai.weekly-cron:0 0 9 * * MON}")
    @SchedulerLock(name = "weeklyFeedback", lockAtMostFor = "3h", lockAtLeastFor = "1h")
    public void runWeekly() {
        runWeekly(LocalDate.now(clock).with(TemporalAdjusters.previous(DayOfWeek.SUNDAY)), false);
    }

    /**
     * 주 종료일을 정해 같은 배치를 돌린다. 이미 실행 중이면 시작하지 않고 false를 돌려준다.
     *
     * @param force true면 같은 주 피드백이 있어도 LLM으로 다시 만들어 덮어쓴다
     */
    public boolean runWeekly(LocalDate weekEnd, boolean force) {
        if (!running.compareAndSet(false, true)) {
            log.warn("AI-01 주간 배치가 이미 실행 중이라 건너뜀 weekEnd={}", weekEnd);
            return false;
        }
        try {
            doRun(weekEnd, force);
            return true;
        } finally {
            running.set(false);
        }
    }

    /**
     * {@link #runWeekly(LocalDate, boolean)}을 별도 스레드에서 시작한다. 개발 환경에서 정기 배치를 기다리지 않고 종료 점검을 확인하려는 용도다 (#166).
     *
     * @return 시작했으면 true, 이미 실행 중이면 false
     */
    public boolean startWeeklyAsync(LocalDate weekEnd, boolean force) {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        Thread.ofVirtual().start(() -> {
            try {
                doRun(weekEnd, force);
            } catch (Exception e) {
                log.error("주간 배치 수동 실행 실패 — weekEnd={}, force={}", weekEnd, force, e);
            } finally {
                running.set(false);
            }
        });
        return true;
    }

    private void doRun(LocalDate weekEnd, boolean force) {
        List<Long> userIds = userRepo.findAllIds();
        log.info("AI-01 주간 시작 weekEnd={} 대상={}명", weekEnd, userIds.size());

        LlmClient llmClient = llm.getIfAvailable();
        if (llmClient != null) {
            // 이전 호출분을 비우고 이 배치만 센다
            llmClient.snapshotStats();
            service.snapshotEnrichStats();
        }
        int ok = 0, skipped = 0, fail = 0;
        for (Long userId : userIds) {
            try {
                if (service.generateWeekly(userId, weekEnd, force).isPresent()) {
                    ok++;
                } else {
                    skipped++;
                    log.info("AI-01 스킵 user={} weekEnd={}", userId, weekEnd);
                }
            } catch (Exception e) {
                fail++;
                log.warn("AI-01 실패 user={}", userId, e);
            }
        }
        log.info("AI-01 주간 완료 weekEnd={} 성공={} 스킵={} 실패={}", weekEnd, ok, skipped, fail);
        if (llmClient != null)
            LlmBatchHealth.report(log, "AI-01", llmClient.snapshotStats(), service.snapshotEnrichStats());
    }
}
