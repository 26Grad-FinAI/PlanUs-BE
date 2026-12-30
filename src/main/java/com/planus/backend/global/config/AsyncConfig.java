package com.planus.backend.global.config;

import java.util.concurrent.Executor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** 비동기 처리 설정. AI 예산 산출 등 장시간 작업용 전용 스레드풀. */
@Configuration
@EnableAsync
public class AsyncConfig {

    @Bean("aiBudgetExecutor")
    public Executor aiBudgetExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(5);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("ai-budget-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        // 풀(최대 5 + 대기열 50)이 차면 제출을 거부해 TaskRejectedException 을 던진다.
        // CallerRunsPolicy 는 요청 스레드가 수 분짜리 AI 호출을 직접 실행하고, 호출부의
        // TaskRejectedException catch(BudgetPlanService)에 도달하지 못했다 (#188).
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 메일 발송 전용 스레드풀 (#188). 요청 스레드가 SMTP 응답을 기다리면, open-in-view 로 요청 끝까지 붙잡힌 DB 커넥션과
     * Tomcat 스레드를 함께 잡는다. 풀이 차면 제출을 거부한다(호출부가 로그만 남긴다).
     */
    @Bean("mailExecutor")
    public Executor mailExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("mail-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
