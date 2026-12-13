package com.jipi.ticket_ledger.payment.application.recovery;


import org.junit.jupiter.api.DisplayName;
import java.util.Objects;
import java.io.IOException;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.io.FileSystemResource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import com.jipi.ticket_ledger.global.config.SchedulingConfiguration;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayCircuitState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;

class PaymentRecoverySchedulerPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesTestConfiguration.class);

    @Test
    void bindsValidMillisecondValuesIncludingZeroGracePeriod() {
        contextRunner.withPropertyValues(
                "payment.recovery-scheduler.grace-ms=0",
                "payment.recovery-scheduler.batch-size=20",
                "payment.recovery-scheduler.fixed-delay-ms=60000",
                "payment.recovery-scheduler.payment-not-found-fail-after=30m"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            PaymentRecoverySchedulerProperties properties = context.getBean(PaymentRecoverySchedulerProperties.class);
            assertThat(properties.graceMs()).isZero();
            assertThat(properties.batchSize()).isEqualTo(20);
            assertThat(properties.fixedDelayMs()).isEqualTo(60_000L);
            assertThat(properties.paymentNotFoundFailAfter()).isEqualTo(Duration.ofMinutes(30));
        });
    }

    @ParameterizedTest(name = "rejects missing {0} when scheduling is disabled")
    @MethodSource("missingRequiredProperties")
    void rejectsMissingRequiredConfigurationEvenWhenSchedulingIsDisabled(String missingProperty) {
        contextRunner.withPropertyValues(
                "app.scheduling.enabled=false",
                propertyValueUnlessMissing("grace-ms", "0", missingProperty),
                propertyValueUnlessMissing("batch-size", "20", missingProperty),
                propertyValueUnlessMissing("fixed-delay-ms", "60000", missingProperty),
                propertyValueUnlessMissing("payment-not-found-fail-after", "30m", missingProperty)
        ).run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest(name = "rejects {1} for {0}")
    @MethodSource("invalidProperties")
    void rejectsInvalidConfigurationValues(String invalidProperty, String invalidValue) {
        contextRunner.withPropertyValues(
                propertyValueUnlessMissing("grace-ms", "0", invalidProperty),
                propertyValueUnlessMissing("batch-size", "20", invalidProperty),
                propertyValueUnlessMissing("fixed-delay-ms", "60000", invalidProperty),
                propertyValueUnlessMissing("payment-not-found-fail-after", "30m", invalidProperty),
                "payment.recovery-scheduler." + invalidProperty + "=" + invalidValue
        ).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void bindsLegacyDockerEnvironmentNamesAheadOfProfileValues() {
        contextRunner
                .withInitializer(context -> {
                    Map<String, Object> legacyEnvironment = Map.of(
                            "PAYMENT_RECOVERY_SCHEDULER_GRACE_MS", "90000",
                            "PAYMENT_RECOVERY_SCHEDULER_FIXED_DELAY_MS", "30000"
                    );
                    context.getEnvironment().getPropertySources().addFirst(
                            new SystemEnvironmentPropertySource("legacy-systemEnvironment", legacyEnvironment)
                    );
                    context.getEnvironment().getPropertySources().addLast(new MapPropertySource(
                            "profile-recovery-scheduler-properties",
                            Map.of(
                                    "payment.recovery-scheduler.grace-ms",
                                    "60000",
                                    "payment.recovery-scheduler.fixed-delay-ms",
                                    "60000"
                            )
                    ));
                })
                .withPropertyValues(
                        "payment.recovery-scheduler.batch-size=10",
                        "payment.recovery-scheduler.payment-not-found-fail-after=30m"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    PaymentRecoverySchedulerProperties properties = context.getBean(PaymentRecoverySchedulerProperties.class);
                    assertThat(properties.graceMs()).isEqualTo(90_000L);
                    assertThat(properties.fixedDelayMs()).isEqualTo(30_000L);
                    assertThat(properties.batchSize()).isEqualTo(10);
                });
    }

    @Test
    void registersFixedDelayFromTheRecoverySchedulerProperty() {
        ApplicationContextRunner schedulerContextRunner = new ApplicationContextRunner()
                .withUserConfiguration(
                        PropertiesTestConfiguration.class,
                        SchedulerTestConfiguration.class
                )
                .withPropertyValues(
                        "app.scheduling.enabled=true",
                        "payment.recovery-scheduler.grace-ms=0",
                        "payment.recovery-scheduler.batch-size=20",
                        "payment.recovery-scheduler.fixed-delay-ms=60000",
                "payment.recovery-scheduler.payment-not-found-fail-after=30m"
                );

        schedulerContextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            TaskScheduler taskScheduler = context.getBean(PaymentRecoverySchedulingConfiguration.TASK_SCHEDULER, TaskScheduler.class);
            verify(taskScheduler).scheduleWithFixedDelay(any(Runnable.class), any(Instant.class), eq(Duration.ofMillis(60_000L)));
        });
    }

    private static Stream<String> missingRequiredProperties() {
        return Stream.of("grace-ms", "batch-size", "fixed-delay-ms", "payment-not-found-fail-after");
    }

    private static Stream<Arguments> invalidProperties() {
        return Stream.of(
                Arguments.of("grace-ms", "-1"),
                Arguments.of("batch-size", "-1"),
                Arguments.of("batch-size", "0"),
                Arguments.of("fixed-delay-ms", "-1"),
                Arguments.of("fixed-delay-ms", "0"),
                Arguments.of("payment-not-found-fail-after", "0s"),
                Arguments.of("payment-not-found-fail-after", "-1s")
        );
    }

    private static String propertyValueUnlessMissing(String property, String value, String missingProperty) {
        if (property.equals(missingProperty)) {
            return "";
        }
        return "payment.recovery-scheduler." + property + "=" + value;
    }

    // 운영에서는 PaymentRecoveryService 가 등록한다. 서비스 전체를 띄우지 않으려고 테스트에서 같은 방식으로 등록한다.
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(PaymentRecoverySchedulerProperties.class)
    static class PropertiesTestConfiguration {
    }

    @Configuration(proxyBeanMethods = false)
    @Import({SchedulingConfiguration.class, PaymentRecoveryScheduler.class})
    static class SchedulerTestConfiguration {

        @Bean
        PaymentRecoveryService paymentRecoveryService() {
            return mock(PaymentRecoveryService.class);
        }

        @Bean
        PaymentGatewayCircuitState paymentGatewayCircuitState() {
            return mock(PaymentGatewayCircuitState.class);
        }

        // 보정은 전용 스케줄러 이름으로 등록된다(#89).
        @Bean(name = PaymentRecoverySchedulingConfiguration.TASK_SCHEDULER)
        TaskScheduler taskScheduler() {
            TaskScheduler taskScheduler = mock(TaskScheduler.class);
            ScheduledFuture<?> future = mock(ScheduledFuture.class);
            doReturn(future).when(taskScheduler).scheduleWithFixedDelay(any(Runnable.class), any(Instant.class), any(Duration.class));
            return taskScheduler;
        }
    }

    @Test
    @DisplayName("#105 운영 기본값: application.yaml 의 대기 시간은 토스 결제 유효 시간(30분)보다 길다. 짧으면 승인될 수 있는 결제를 FAILED 로 만든다")
    void shippedNotFoundWindowOutlivesTossPaymentValidity() throws IOException {
        String value = (String) new YamlPropertySourceLoader()
                .load("application", new FileSystemResource("src/main/resources/application.yaml")).stream()
                .map(source -> source.getProperty("payment.recovery-scheduler.payment-not-found-fail-after"))
                .filter(Objects::nonNull)
                .findFirst().orElseThrow();

        assertThat(DurationStyle.detectAndParse(value)).isGreaterThan(Duration.ofMinutes(30));
    }
}
