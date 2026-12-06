package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.global.log.LogEvents;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 하루 1회 전날 대사를 실행한다(#101). on/off·cron 은 yaml(payment.reconciliation.scheduler.*).
 * 대사는 Toss 호출(최대 60초/페이지)을 포함하므로 전용 단일 스레드 스케줄러에서 돌려 대기열 입장·만료(기본 스케줄러)를
 * 막지 않는다(#89 와 같은 이유). 전역 스케줄링(app.scheduling.enabled)이 꺼져 있으면 실행되지 않는다.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "payment.reconciliation.scheduler.enabled", havingValue = "true")
public class PaymentReconciliationScheduler {

    public static final String TASK_SCHEDULER = "paymentReconciliationTaskScheduler";

    private final PaymentReconciliationService reconciliationService;
    private final Clock clock;
    private final ZoneId serviceZone;

    public PaymentReconciliationScheduler(PaymentReconciliationService reconciliationService, Clock clock,
                                          @Value("${app.time.service-zone}") String serviceZone) {
        this.reconciliationService = reconciliationService;
        this.clock = clock;
        this.serviceZone = ZoneId.of(serviceZone);
    }

    @Scheduled(cron = "${payment.reconciliation.scheduler.cron}", zone = "${app.time.service-zone}",
            scheduler = TASK_SCHEDULER)
    public void reconcileYesterday() {
        LocalDate yesterday = LocalDate.now(clock.withZone(serviceZone)).minusDays(1);
        try {
            reconciliationService.run(yesterday);
        } catch (IllegalStateException alreadyDoneOrRunning) {
            // 이미 마쳤거나 실행 중(관리자가 먼저 돌린 경우 등): 정상 상황이라 경고만 남긴다.
            log.warn("event={} targetDate={} message={}", LogEvents.PAYMENT_RECONCILIATION_SKIPPED, yesterday,
                    alreadyDoneOrRunning.getMessage());
        } catch (RuntimeException exception) {
            log.error("event={} targetDate={}", LogEvents.PAYMENT_RECONCILIATION_FAILED, yesterday, exception);
        }
    }

    @Bean(name = TASK_SCHEDULER, defaultCandidate = false)
    static ThreadPoolTaskScheduler paymentReconciliationTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("payment-reconciliation-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }
}
