package com.jipi.ticket_ledger.payment.application.recovery;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 회색지대 보정 스케줄러 설정(payment.recovery-scheduler.*). 값이 없거나 범위를 벗어나면 기동 시 실패한다
 * (스케줄링을 꺼도 바인딩·검증은 한다). 등록은 {@link PaymentRecoveryService} 의 @EnableConfigurationProperties.
 *
 * @param graceMs      회색지대 진입 후 보정 대상이 되기까지 기다리는 시간(0 이상)
 * @param batchSize    한 주기에 처리할 최대 건수(1 이상)
 * @param fixedDelayMs 주기(1 이상, @Scheduled 는 같은 키의 placeholder 를 읽는다)
 * @param paymentNotFoundFailAfter 승인 요청 후 이 시간이 지나면 PG 조회의 "존재하지 않는 결제"를 실패로 확정한다(0 초과).
 *                                 PG 에서 더는 승인될 수 없는 시간이어야 한다
 */
@ConfigurationProperties(prefix = "payment.recovery-scheduler")
public record PaymentRecoverySchedulerProperties(
        Long graceMs,
        Integer batchSize,
        Long fixedDelayMs,
        Duration paymentNotFoundFailAfter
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
        if (paymentNotFoundFailAfter == null || !paymentNotFoundFailAfter.isPositive()) {
            throw new IllegalArgumentException("payment.recovery-scheduler.payment-not-found-fail-after는 0보다 커야 합니다.");
        }
    }
}
