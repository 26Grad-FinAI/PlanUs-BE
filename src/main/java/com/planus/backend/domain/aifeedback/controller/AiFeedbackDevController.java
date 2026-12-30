package com.planus.backend.domain.aifeedback.controller;

import com.planus.backend.domain.aifeedback.batch.WeeklyFeedbackScheduler;
import com.planus.backend.domain.aifeedback.service.AiFeedbackService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 개발·검증용 내부 엔드포인트. dev/local 프로필에서만 활성화.
 */
@Tag(name = "AI Feedback (Dev)", description = "AI 피드백 개발·검증용 내부 API (dev/local 프로필 전용)")
@RestController
@Profile({"dev", "local"})
@RequestMapping("/internal/aifeedback")
public class AiFeedbackDevController {

    private static final Logger log = LoggerFactory.getLogger(AiFeedbackDevController.class);

    private final AiFeedbackService feedbackService;
    private final WeeklyFeedbackScheduler weeklyScheduler;

    /**
     * @param feedbackService 주간 피드백 생성 서비스
     * @param weeklyScheduler 주간 배치 (전체 사용자 대상 수동 실행용)
     */
    public AiFeedbackDevController(AiFeedbackService feedbackService, WeeklyFeedbackScheduler weeklyScheduler) {
        this.feedbackService = feedbackService;
        this.weeklyScheduler = weeklyScheduler;
    }

    @Operation(
            summary = "주간 배치 수동 실행 (전체 사용자)",
            description =
                    """
                    정기 주간 배치와 같은 경로로 전체 사용자를 돌려, 배치 종료 시 LLM 호출 점검(`AI-01 LLM 호출 …`, `LLM 이상 감지`)이 로그에 남게 한다.

                    **응답:** 시작만 알리고 바로 돌아온다. 결과는 서버 로그의 `AI-01 주간 완료`·`AI-01 LLM 호출` 줄에서 본다.
                    **비용 주의:** force=true면 전체 사용자의 같은 주 피드백을 LLM으로 다시 만든다(사용자 수만큼 API 비용). 기본 false는 이미 있는 주는 LLM을 부르지 않는다.
                    **주의사항:** weekEnd는 일요일이어야 한다(아니면 400). 정기 배치를 포함해 이미 실행 중이면 거절한다. dev/local 프로필에서만 활성화된다.""")
    @PostMapping("/run-weekly-batch")
    public Map<String, Object> runWeeklyBatch(
            @Parameter(description = "주간 종료일(일요일)", example = "2026-11-29")
                    @RequestParam
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate weekEnd,
            @Parameter(description = "true면 같은 주 피드백이 있어도 다시 생성해 덮어씀 (기본 false)", example = "false")
                    @RequestParam(defaultValue = "false")
                    boolean force) {
        if (weekEnd.getDayOfWeek() != java.time.DayOfWeek.SUNDAY) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "weekEnd는 일요일이어야 합니다: " + weekEnd);
        }
        if (!weeklyScheduler.startWeeklyAsync(weekEnd, force)) {
            return Map.of("started", false, "reason", "이미 실행 중입니다.");
        }
        return Map.of("started", true, "weekEnd", weekEnd.toString(), "force", force);
    }

    @Operation(
            summary = "마지막 배치의 LLM 점검 결과",
            description =
                    """
                    마지막으로 끝난 배치(주간·월말)의 LLM 호출 요약과 이상 감지 문구를 돌려준다. 서버 로그에 접근하지 못할 때 확인용이다.
                    alerts가 비어 있으면 이상 없음. 서버를 재시작하면 사라지며, 그 사이 배치가 없었으면 ran=false.""")
    @GetMapping("/last-batch-health")
    public Map<String, Object> lastBatchHealth() {
        var last = com.planus.backend.domain.aifeedback.llm.LlmBatchHealth.last();
        if (last == null) {
            return Map.of("ran", false);
        }
        return Map.of(
                "ran", true,
                "batch", last.batch(),
                "finishedAt", last.finishedAt().toString(),
                "summary", last.summary(),
                "alerts", last.alerts());
    }

    @Operation(
            summary = "주간 피드백 수동 실행",
            description =
                    """
                    주간 AI 피드백 생성을 수동으로 실행한다. 스케줄러를 기다리지 않고 검증할 때 사용한다.

                    **weekEnd 형식:** yyyy-MM-dd (예: 2026-10-25)
                    **응답 필드:**
                    - created=true: 피드백 생성 성공. id, confidence, adviceType, feedback 포함.
                    - created=false: generateWeekly가 Optional.empty를 반환한 경우 또는 오류 발생. reason 또는 error 필드에 상세 사유 포함.
                    **주의사항:**
                    - 같은 주 피드백이 이미 있으면 기존 피드백을 그대로 반환한다(LLM 미호출). 다시 생성하려면 force=true.
                    - dev/local 프로필에서만 활성화된다. 운영 환경에서는 접근 불가.""")
    @GetMapping("/run-weekly")
    public Map<String, Object> runWeekly(
            @Parameter(description = "대상 사용자 ID", example = "1") @RequestParam Long userId,
            @Parameter(description = "주간 종료일", example = "2026-10-25")
                    @RequestParam
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate weekEnd,
            @Parameter(description = "true면 같은 주 피드백이 있어도 다시 생성해 덮어씀 (기본 false)", example = "false")
                    @RequestParam(defaultValue = "false")
                    boolean force) {
        try {
            return feedbackService
                    .generateWeekly(userId, weekEnd, force)
                    .<Map<String, Object>>map(fb -> {
                        Map<String, Object> response = new HashMap<>();
                        response.put("created", true);
                        response.put("id", fb.getId());
                        response.put("confidence", fb.getConfidence());
                        response.put("adviceType", fb.getAdviceType());
                        response.put("feedback", fb.getFeedbackText());
                        return response;
                    })
                    .orElse(Map.of("created", false, "reason", "생성 조건 미충족(예산 초과·이상치·카테고리 초과 없음)"));
        } catch (Exception e) {
            log.error("주간 피드백 수동 실행 실패 — userId={}, weekEnd={}", userId, weekEnd, e);
            return Map.of("created", false, "error", "피드백 생성 중 오류가 발생했습니다.");
        }
    }

    @Operation(
            summary = "월간 피드백 수동 실행",
            description =
                    """
                    월말 결산 AI 피드백 생성을 수동으로 실행한다. 스케줄러를 기다리지 않고 검증할 때 사용한다.

                    **yearMonth 형식:** yyyy-MM (예: 2026-10)
                    **응답 필드:**
                    - created=true: 피드백 생성 성공. id, feedback 포함.
                    - created=false: generateMonthEnd가 Optional.empty를 반환한 경우 또는 오류 발생. reason 또는 error 필드에 상세 사유 포함.
                    **주의사항:**
                    - dev/local 프로필에서만 활성화된다. 운영 환경에서는 접근 불가.""")
    @GetMapping("/run-month-end")
    public Map<String, Object> runMonthEnd(
            @Parameter(description = "대상 사용자 ID", example = "5") @RequestParam Long userId,
            @Parameter(description = "결산 대상 연월", example = "2026-10") @RequestParam @DateTimeFormat(pattern = "yyyy-MM")
                    YearMonth yearMonth) {
        try {
            return feedbackService
                    .generateMonthEnd(userId, yearMonth)
                    .<Map<String, Object>>map(fb -> {
                        Map<String, Object> response = new HashMap<>();
                        response.put("created", true);
                        response.put("id", fb.getId());
                        response.put("feedback", fb.getFeedbackText());
                        return response;
                    })
                    .orElse(Map.of("created", false, "reason", "생성 조건 미충족(사용자·예산·지출 없음)"));
        } catch (Exception e) {
            log.error("월간 피드백 수동 실행 실패 — userId={}, yearMonth={}", userId, yearMonth, e);
            return Map.of("created", false, "error", "피드백 생성 중 오류가 발생했습니다.");
        }
    }
}
