package com.jipi.ticket_ledger.global.config;

import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 전용 단일 스레드 스케줄러 생성. Outbox relay·이벤트 보존 정리처럼 기본 스케줄러(만료·보정)와 스레드를 나눠야 하는
 * 작업이 쓴다. 종료 시 진행 중 작업을 최대 10초 기다린다.
 */
public final class SingleThreadTaskSchedulers {

    private static final int AWAIT_TERMINATION_SECONDS = 10;

    private SingleThreadTaskSchedulers() {
    }

    public static ThreadPoolTaskScheduler create(String threadNamePrefix) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix(threadNamePrefix);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        return scheduler;
    }
}
