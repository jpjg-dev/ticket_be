package com.jipi.ticket_ledger.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 거래 대사 결과 한 행(#101). 쓰기는 재시작 중복을 막으려 {@link PaymentReconciliationItemRepository} 의
 * INSERT ... ON CONFLICT DO NOTHING 으로만 하고, 이 엔티티는 관리자 조회용이다.
 */
@Getter
@Entity
@Table(name = "payment_reconciliation_items")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentReconciliationItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private LocalDate targetDate;

    @Column(length = 64)
    private String transactionKey;

    private Long paymentId;

    @Column(nullable = false, length = 100)
    private String orderId;

    @Column(length = 200)
    private String paymentKey;

    @Column(length = 30)
    private String pgStatus;

    private Long pgAmount;

    @Column(length = 20)
    private String ourStatus;

    private Integer ourAmount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private PaymentReconciliationResult result;

    @Column(nullable = false, length = 50)
    private String reason;

    @Column(nullable = false)
    private Instant createdAt;
}
