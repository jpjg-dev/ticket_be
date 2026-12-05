package com.jipi.ticket_ledger.payment.application.recovery;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 결제 보정 전용 단일 스레드 스케줄러(#89). 기본 스케줄러(대기열 입장·예약 만료)와 스레드를 나눈다.
 * 기본 후보가 아니므로 다른 @Scheduled 는 계속 Spring 기본 스케줄러를 쓴다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class PaymentRecoverySchedulingConfiguration {

    public static final String TASK_SCHEDULER = "paymentRecoveryTaskScheduler";

    @Bean(name = TASK_SCHEDULER, defaultCandidate = false)
    public ThreadPoolTaskScheduler paymentRecoveryTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("payment-recovery-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }
}
