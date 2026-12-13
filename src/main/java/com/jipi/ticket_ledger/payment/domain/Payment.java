package com.jipi.ticket_ledger.payment.domain;

import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Objects;

@Getter
@Entity
@Table(name = "payments")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payment {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "reservation_group_id", unique = true, nullable = false)
    private ReservationGroup reservationGroup;

    // 좌석 합계(부가세 제외).
    @Column(nullable = false)
    private Integer amount;

    // 생성 시점 스냅샷(V6). 이후 VAT 규칙이 바뀌어도 이미 만든 결제의 승인·환불 금액은 그대로다.
    @Column(nullable = false)
    private Integer vatAmount;

    // PG 승인·취소 금액 = amount + vatAmount (DB CHECK payments_total_amount_check).
    @Column(nullable = false)
    private Integer totalAmount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentStatus status;

    @Column(nullable = false)
    private Instant requestedAt;

    private Instant confirmingAt;

    private Instant approvedAt;

    private Instant cancelingAt;

    private Instant canceledAt;

    @Column(nullable = false, unique = true, length = 100)
    private String orderId;

    // PG 응답을 검증한 뒤에만 채운다(approve).
    @Column(unique = true, length = 200)
    private String paymentKey;

    // 승인 요청 때 받은, 아직 검증되지 않은 결제키(#105). 유니크가 아니다 — 남의 키를 적어 그 사람의 승인을 막지 못하게.
    // V14 전이거나 배포 중 구버전 인스턴스가 만든 CONFIRMING 행은 null 이다.
    @Column(length = 200)
    private String requestedPaymentKey;

    @Column(length = 50)
    private String pgStatus;

    @Column(length = 50)
    private String method;

    @Column(nullable = false, length = 10)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    private PaymentReviewReason reviewReason;

    /**
     * PG 취소 멱등키. 사용자 취소·재취소(보정)·CONFIRMING 보정 환불이 모두 이 키를 써야 PG 가 같은 취소로 dedupe 한다.
     * 트랜잭션 밖(PG 호출 구간)에서는 엔티티 대신 id 만 들고 있으므로 정적 메서드로 둔다.
     */
    public static String cancelIdempotencyKey(Long paymentId) {
        return "cancel:" + paymentId;
    }

    /** PG 승인 멱등키. 같은 주문의 승인 재요청이 PG 에서 같은 승인으로 dedupe 된다. */
    public static String confirmIdempotencyKey(String orderId) {
        return "confirm:" + orderId;
    }

    public Payment(ReservationGroup reservationGroup, Integer amount, Instant now, String orderId) {
        this(reservationGroup, amount, now, orderId, "KRW");
    }

    public Payment(ReservationGroup reservationGroup, Integer amount, Instant now, String orderId, String currency) {
        // 0원 결제는 PG 승인 대상이 아니다(DB payments_amount_check). DB 오류(500) 대신 도메인에서 400 으로 거절한다.
        if (amount == null || amount <= 0) {
            throw new IllegalArgumentException("결제 금액은 0보다 커야 합니다.");
        }
        PaymentAmount snapshot = PaymentAmount.fromSeatTotalAmount(amount);
        this.reservationGroup = reservationGroup;
        this.amount = snapshot.seatTotalAmount();
        this.vatAmount = snapshot.vatAmount();
        this.totalAmount = snapshot.totalAmount();
        this.status = PaymentStatus.READY;
        this.requestedAt = now;
        this.orderId = orderId;
        this.currency = currency;
    }

    // 저장된 스냅샷을 돌려준다(다시 계산하지 않는다).
    public PaymentAmount paymentAmount() {
        return new PaymentAmount(this.amount, this.vatAmount, this.totalAmount);
    }

    public Integer totalAmountWithVat() {
        return this.totalAmount;
    }

    public void confirming(String requestedPaymentKey, Instant confirmingAt) {
        if (this.status != PaymentStatus.READY) {
            throw new IllegalStateException("결제 대기 상태에서만 승인 진행 상태로 변경할 수 있습니다.");
        }
        if (requestedPaymentKey == null || requestedPaymentKey.isBlank()) {
            throw new IllegalArgumentException("결제키는 필수입니다.");
        }
        Objects.requireNonNull(confirmingAt, "승인 진행 시각은 필수입니다.");
        this.status = PaymentStatus.CONFIRMING;
        this.requestedPaymentKey = requestedPaymentKey;
        this.confirmingAt = confirmingAt;
    }

    public void approve(String paymentKey, String method, String pgStatus, Instant approvedAt) {
        if (this.status != PaymentStatus.CONFIRMING) {
            throw new IllegalStateException("승인 진행 상태의 결제만 승인 완료할 수 있습니다.");
        }
        Objects.requireNonNull(approvedAt, "승인 완료 시각은 필수입니다.");
        this.paymentKey = paymentKey;
        this.method = method;
        this.pgStatus = pgStatus;
        this.status = PaymentStatus.APPROVED;
        this.approvedAt = approvedAt;
    }

    public void fail() {
        if (this.status != PaymentStatus.READY && this.status != PaymentStatus.CONFIRMING) {
            throw new IllegalStateException("결제 대기 또는 승인 진행 상태에서만 실패 처리할 수 있습니다.");
        }
        this.status = PaymentStatus.FAILED;
    }

    public void startCanceling(Instant now) {
        if (this.status != PaymentStatus.APPROVED) {
            throw new IllegalStateException("승인된 결제만 취소를 시작할 수 있습니다.");
        }
        Objects.requireNonNull(now, "취소 시작 시각은 필수입니다.");
        this.status = PaymentStatus.CANCELING;
        this.cancelingAt = now;
    }

    public void cancel(Instant canceledAt) {
        if (this.status != PaymentStatus.CANCELING) {
            throw new IllegalStateException("취소 진행 중인 결제만 취소 완료할 수 있습니다.");
        }
        Objects.requireNonNull(canceledAt, "취소 완료 시각은 필수입니다.");
        this.status = PaymentStatus.CANCELED;
        this.canceledAt = canceledAt;
    }

    public void holdForConfirmReview(PaymentReviewReason reason) {
        if (this.status != PaymentStatus.CONFIRMING) {
            throw new IllegalStateException("승인 진행 중인 결제만 승인 수동 확인 상태로 보류할 수 있습니다.");
        }
        Objects.requireNonNull(reason, "수동 확인 사유는 필수입니다.");
        this.status = PaymentStatus.CONFIRM_REVIEW;
        this.reviewReason = reason;
    }

    public void holdForCancelReview(PaymentReviewReason reason) {
        if (this.status != PaymentStatus.CANCELING) {
            throw new IllegalStateException("취소 진행 중인 결제만 취소 수동 확인 상태로 보류할 수 있습니다.");
        }
        Objects.requireNonNull(reason, "수동 확인 사유는 필수입니다.");
        this.status = PaymentStatus.CANCEL_REVIEW;
        this.reviewReason = reason;
    }

    public void failFromReview() {
        if (this.status != PaymentStatus.CONFIRM_REVIEW) {
            throw new IllegalStateException("승인 수동 확인 상태의 결제만 실패로 종결할 수 있습니다.");
        }
        this.status = PaymentStatus.FAILED;
    }

    public void cancelFromReview(Instant canceledAt) {
        if (this.status != PaymentStatus.CANCEL_REVIEW) {
            throw new IllegalStateException("취소 수동 확인 상태의 결제만 취소 완료로 종결할 수 있습니다.");
        }
        Objects.requireNonNull(canceledAt, "취소 완료 시각은 필수입니다.");
        this.status = PaymentStatus.CANCELED;
        this.canceledAt = canceledAt;
    }

}
