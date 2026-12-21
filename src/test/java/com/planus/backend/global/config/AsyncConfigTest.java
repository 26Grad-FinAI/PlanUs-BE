package com.planus.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class AsyncConfigTest {

    @Test
    @DisplayName("aiBudgetExecutor 는 풀과 대기열이 차면 요청 스레드에서 실행하지 않고 제출을 거부한다")
    void aiBudgetExecutor_rejectsWhenSaturated_insteadOfRunningOnCaller() throws Exception {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) new AsyncConfig().aiBudgetExecutor();
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> ranOn = new AtomicReference<>();
        try {
            // 최대 5 + 대기열 50 = 55개까지 받는다
            int capacity = executor.getMaxPoolSize() + 50;
            for (int i = 0; i < capacity; i++) {
                executor.execute(() -> {
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }

            String caller = Thread.currentThread().getName();
            assertThatThrownBy(() -> executor.execute(
                            () -> ranOn.set(Thread.currentThread().getName())))
                    .isInstanceOf(TaskRejectedException.class);
            assertThat(ranOn.get()).as("요청(호출) 스레드 %s 에서 실행되면 안 된다", caller).isNull();
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }
}
