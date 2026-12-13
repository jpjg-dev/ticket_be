package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.global.config.SchedulingConfiguration;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayCircuitState;
import com.jipi.ticket_ledger.queue.application.QueueAdmissionMetrics;
import com.jipi.ticket_ledger.queue.application.QueueAdmissionScheduler;
import com.jipi.ticket_ledger.queue.application.QueueAdmissionStore;
import com.jipi.ticket_ledger.reservation.application.ReservationExpirationScheduler;
import com.jipi.ticket_ledger.reservation.application.ReservationExpirationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// #89: 결제 보정이 PG 지연으로 오래 걸려도 대기열 입장·예약 만료 스케줄러는 다른 스레드에서 주기대로 돈다.
class PaymentRecoverySchedulerIsolationTest {

    private static final CountDownLatch RELEASE_RECOVERY = new CountDownLatch(1);
    private static final CountDownLatch RECOVERY_BLOCKED = new CountDownLatch(1);
    private static final Set<String> RECOVERY_THREADS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger ADMISSION_RUNS = new AtomicInteger();
    private static final AtomicInteger EXPIRATION_RUNS = new AtomicInteger();

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
            .withUserConfiguration(IsolationTestConfiguration.class)
            // build.gradle 이 테스트 JVM 에 app.scheduling.enabled=false 를 주므로 이 테스트에서만 켠다.
            .withPropertyValues(
                    "app.scheduling.enabled=true",
                    "payment.recovery-scheduler.grace-ms=0",
                    "payment.recovery-scheduler.payment-not-found-fail-after=30m",
                    "payment.recovery-scheduler.batch-size=20",
                    "payment.recovery-scheduler.fixed-delay-ms=10",
                    "queue.admission.fixed-delay-ms=20",
                    "reservation.expire-scheduler.fixed-delay-ms=20",
                    "reservation.expire-scheduler.batch-size=100"
            );

    @Test
    @DisplayName("보정이 PG 지연으로 막혀 있는 동안에도 대기열 입장·예약 만료가 계속 실행되고, 보정은 전용 스레드에서 돈다")
    void slowRecoveryDoesNotBlockQueueAdmissionAndExpiration() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            try {
                // 보정이 PG 지연으로 막힌 뒤부터 센다. 그 동안 다른 스케줄러가 여러 번 돌아야 한다.
                assertThat(RECOVERY_BLOCKED.await(5, TimeUnit.SECONDS)).as("보정 주기 시작").isTrue();
                int admissionBaseline = ADMISSION_RUNS.get();
                int expirationBaseline = EXPIRATION_RUNS.get();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((ADMISSION_RUNS.get() < admissionBaseline + 5 || EXPIRATION_RUNS.get() < expirationBaseline + 5)
                        && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }

                assertThat(ADMISSION_RUNS.get()).isGreaterThanOrEqualTo(admissionBaseline + 5);
                assertThat(EXPIRATION_RUNS.get()).isGreaterThanOrEqualTo(expirationBaseline + 5);
                assertThat(RECOVERY_THREADS).allMatch(name -> name.startsWith("payment-recovery-"));
            } finally {
                RELEASE_RECOVERY.countDown();
            }
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(PaymentRecoverySchedulerProperties.class)
    @Import({
            SchedulingConfiguration.class,
            PaymentRecoverySchedulingConfiguration.class,
            PaymentRecoveryScheduler.class,
            QueueAdmissionScheduler.class,
            ReservationExpirationScheduler.class
    })
    static class IsolationTestConfiguration {

        @Bean
        PaymentRecoveryService paymentRecoveryService() {
            PaymentRecoveryService service = mock(PaymentRecoveryService.class);
            when(service.reconcileStaleConfirmingPayments(any(Duration.class), anyInt())).thenAnswer(invocation -> {
                RECOVERY_THREADS.add(Thread.currentThread().getName());
                RECOVERY_BLOCKED.countDown();
                RELEASE_RECOVERY.await(10, TimeUnit.SECONDS);
                return 0;
            });
            return service;
        }

        @Bean
        PaymentGatewayCircuitState paymentGatewayCircuitState() {
            return mock(PaymentGatewayCircuitState.class);
        }

        @Bean
        QueueAdmissionStore queueAdmissionStore() {
            QueueAdmissionStore store = mock(QueueAdmissionStore.class);
            when(store.admitNextForActiveSchedules()).thenAnswer(invocation -> {
                ADMISSION_RUNS.incrementAndGet();
                return 0;
            });
            return store;
        }

        @Bean
        QueueAdmissionMetrics queueAdmissionMetrics() {
            return mock(QueueAdmissionMetrics.class);
        }

        @Bean
        ReservationExpirationService reservationExpirationService() {
            ReservationExpirationService service = mock(ReservationExpirationService.class);
            when(service.expireAll()).thenAnswer(invocation -> {
                EXPIRATION_RUNS.incrementAndGet();
                return 0;
            });
            return service;
        }
    }
}
