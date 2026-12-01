package com.jipi.ticket_ledger.payment.application.recovery;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 회색지대 보정 스케줄러 설정(payment.recovery-scheduler.*). 값이 없거나 범위를 벗어나면 기동 시 실패한다
 * (스케줄링을 꺼도 바인딩·검증은 한다). 등록은 {@link PaymentRecoveryService} 의 @EnableConfigurationProperties.
 *
 * @param graceMs      회색지대 진입 후 보정 대상이 되기까지 기다리는 시간(0 이상)
 * @param batchSize    한 주기에 처리할 최대 건수(1 이상)
 * @param fixedDelayMs 주기(1 이상, @Scheduled 는 같은 키의 placeholder 를 읽는다)
 */
@ConfigurationProperties(prefix = "payment.recovery-scheduler")
public record PaymentRecoverySchedulerProperties(
        Long graceMs,
        Integer batchSize,
        Long fixedDelayMs
) {

    public PaymentRecoverySchedulerProperties {
        if (graceMs == null || graceMs < 0) {
            throw new IllegalArgumentException("payment.recovery-scheduler.grace-ms는 0 이상이어야 합니다.");
        }
        if (batchSize == null || batchSize <= 0) {
            throw new IllegalArgumentException("payment.recovery-scheduler.batch-size는 1 이상이어야 합니다.");
        }
        if (fixedDelayMs == null || fixedDelayMs <= 0) {
            throw new IllegalArgumentException("payment.recovery-scheduler.fixed-delay-ms는 1 이상이어야 합니다.");
        }
    }
}
