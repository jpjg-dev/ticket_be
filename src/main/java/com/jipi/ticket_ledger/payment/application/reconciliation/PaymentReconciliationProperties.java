package com.jipi.ticket_ledger.payment.application.reconciliation;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * 거래 대사 Job 설정(#101).
 *
 * @param chunkSize 한 번에 커밋하는 거래 수. chunk 지향 처리에서 "읽기 N개 → 쓰기 1회 → 커밋"의 N 이다.
 * @param pageSize  Toss 거래 조회 한 번의 limit(문서상 기본 100, 최대 5000).
 */
@Validated
@ConfigurationProperties("payment.reconciliation")
public record PaymentReconciliationProperties(int chunkSize, int pageSize) {

    public PaymentReconciliationProperties {
        if (chunkSize <= 0 || pageSize <= 0 || pageSize > 5000) {
            throw new IllegalArgumentException("payment.reconciliation.chunk-size 는 1 이상, page-size 는 1~5000 이어야 합니다.");
        }
    }
}
