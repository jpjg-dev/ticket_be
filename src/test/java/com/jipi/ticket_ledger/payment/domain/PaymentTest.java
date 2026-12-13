package com.jipi.ticket_ledger.payment.domain;

import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaymentTest {
    private static final Instant NOW = Instant.parse("2026-09-09T00:00:00Z");

    private Payment approvedPayment() {
        User user = new User("user@test.com", "password", "테스터", LocalDateTime.now());
        ReservationGroup group = new ReservationGroup(
                user,
                NOW,
                NOW.plusSeconds(300)
        );
        Payment payment = new Payment(group, 10000, NOW, "order-cancel-guard", "KRW");
        payment.confirming("pay-key", NOW);
        payment.approve("pay-key", "CARD", "DONE", NOW);
        return payment;
    }

    @Test
    @DisplayName("금액 스냅샷: 생성 시 부가세·총액을 한 번 계산해 저장하고, 이후에는 저장값을 돌려준다")
    void amountSnapshotIsComputedOnceAndReturnedAsStored() {
        User user = new User("user@test.com", "password", "테스터", LocalDateTime.now());
        Payment payment = new Payment(new ReservationGroup(user, NOW, NOW.plusSeconds(300)), 95_005, NOW, "order-snapshot");

        assertEquals(9_501, payment.getVatAmount());
        assertEquals(104_506, payment.getTotalAmount());
        assertEquals(new PaymentAmount(95_005, 9_501, 104_506), payment.paymentAmount());
        assertEquals(104_506, payment.totalAmountWithVat());

        // 저장값(예: 과거 규칙으로 만든 결제)을 다시 계산하지 않는다.
        ReflectionTestUtils.setField(payment, "vatAmount", 9_000);
        ReflectionTestUtils.setField(payment, "totalAmount", 104_005);
        assertEquals(104_005, payment.totalAmountWithVat());
        assertEquals(new PaymentAmount(95_005, 9_000, 104_005), payment.paymentAmount());
    }

    @Test
    @DisplayName("결제 생성: 0원 이하 금액은 도메인에서 거절한다(DB payments_amount_check 전에 400)")
    void paymentRejectsNonPositiveAmount() {
        User user = new User("user@test.com", "password", "테스터", LocalDateTime.now());
        ReservationGroup group = new ReservationGroup(user, NOW, NOW.plusSeconds(300));

        assertThrows(IllegalArgumentException.class, () -> new Payment(group, 0, NOW, "order-zero"));
        assertThrows(IllegalArgumentException.class, () -> new Payment(group, -1, NOW, "order-negative"));
    }

    @Test
    @DisplayName("PaymentAmount: 총액이 결제 금액과 부가세의 합이 아니거나 값이 비면 만들 수 없다")
    void paymentAmountRejectsInconsistentTotal() {
        assertThrows(IllegalArgumentException.class, () -> new PaymentAmount(1_000, 100, 1_101));
        assertThrows(IllegalArgumentException.class, () -> new PaymentAmount(1_000, null, 1_100));
    }

    @Test
    @DisplayName("confirming: null 시각이면 READY 상태와 시각을 변경하지 않는다")
    void confirmingRejectsNullWithoutMutation() {
        Payment payment = readyPayment();

        assertThrows(NullPointerException.class, () -> payment.confirming("pay-key", null));

        assertEquals(PaymentStatus.READY, payment.getStatus());
        assertNull(payment.getConfirmingAt());
    }

    @Test
    @DisplayName("#105 confirming: 요청한 결제키를 저장하고, 검증 전이라 payment_key 는 비워 둔다. 빈 키는 거절한다")
    void confirmingStoresRequestedKeyOnly() {
        Payment payment = readyPayment();

        assertThrows(IllegalArgumentException.class, () -> payment.confirming(null, NOW));
        assertThrows(IllegalArgumentException.class, () -> payment.confirming(" ", NOW));
        assertEquals(PaymentStatus.READY, payment.getStatus());

        payment.confirming("requested-key", NOW);

        assertEquals("requested-key", payment.getRequestedPaymentKey());
        assertNull(payment.getPaymentKey());
    }

    @Test
    @DisplayName("approve: null 시각이면 CONFIRMING 상태와 PG 필드를 변경하지 않는다")
    void approveRejectsNullWithoutMutation() {
        Payment payment = readyPayment();
        payment.confirming("pay-key", NOW);

        assertThrows(NullPointerException.class, () -> payment.approve("pay-key", "CARD", "DONE", null));

        assertEquals(PaymentStatus.CONFIRMING, payment.getStatus());
        assertNull(payment.getPaymentKey());
        assertNull(payment.getApprovedAt());
    }

    @Test
    @DisplayName("startCanceling: APPROVED 결제를 CANCELING 으로 전이하고 cancelingAt 을 기록한다")
    void startCancelingFromApproved() {
        Payment payment = approvedPayment();
        Instant now = Instant.now();

        payment.startCanceling(now);

        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
        assertEquals(now, payment.getCancelingAt());
    }

    @Test
    @DisplayName("startCanceling: APPROVED 가 아니면 예외가 발생한다")
    void startCancelingRejectsNonApproved() {
        Payment ready = readyPayment();

        assertThrows(IllegalStateException.class, () -> ready.startCanceling(NOW));
        assertEquals(PaymentStatus.READY, ready.getStatus());
    }

    @Test
    @DisplayName("startCanceling: null 시각이면 APPROVED 상태를 변경하지 않는다")
    void startCancelingRejectsNullWithoutMutation() {
        Payment payment = approvedPayment();

        assertThrows(NullPointerException.class, () -> payment.startCanceling(null));

        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertNull(payment.getCancelingAt());
    }

    @Test
    @DisplayName("cancel: CANCELING 결제만 CANCELED 로 완료할 수 있다")
    void cancelFromCanceling() {
        Payment payment = approvedPayment();
        payment.startCanceling(Instant.now());

        payment.cancel(Instant.now());

        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
        assertNotNull(payment.getCanceledAt());
    }

    @Test
    @DisplayName("cancel: APPROVED 에서 직접 취소하면 예외가 발생한다(CANCELING 경유 강제 회귀)")
    void cancelRejectsApprovedDirectly() {
        Payment payment = approvedPayment();

        assertThrows(IllegalStateException.class, () -> payment.cancel(Instant.now()));
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
    }

    @Test
    @DisplayName("cancel: null 시각이면 CANCELING 상태를 변경하지 않는다")
    void cancelRejectsNullWithoutMutation() {
        Payment payment = approvedPayment();
        payment.startCanceling(NOW);

        assertThrows(NullPointerException.class, () -> payment.cancel(null));

        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
        assertNull(payment.getCanceledAt());
    }

    @Test
    @DisplayName("totalAmountWithVat: 결제 공급가에 VAT 10%를 더한 총 결제 금액을 반환한다")
    void totalAmountWithVat() {
        User user = new User("user@test.com", "password", "테스터", LocalDateTime.now());
        ReservationGroup group = new ReservationGroup(
                user,
                NOW,
                NOW.plusSeconds(300)
        );
        Payment payment = new Payment(group, 10000, NOW, "order-payment-total", "KRW");

        assertEquals(11000, payment.totalAmountWithVat());
    }

    @ParameterizedTest
    @CsvSource({
            "0, 0, 0",
            "1, 0, 1",
            "4, 0, 4",
            "5, 1, 6",
            "9, 1, 10",
            "10, 1, 11",
            "11, 1, 12",
            "10001, 1000, 11001"
    })
    @DisplayName("PaymentAmount: 원 단위 정수 계산으로 VAT와 총액을 계산한다")
    void paymentAmount(Integer seatTotalAmount, Integer expectedVatAmount, Integer expectedTotalAmount) {
        PaymentAmount amount = PaymentAmount.fromSeatTotalAmount(seatTotalAmount);

        assertEquals(seatTotalAmount, amount.seatTotalAmount());
        assertEquals(expectedVatAmount, amount.vatAmount());
        assertEquals(expectedTotalAmount, amount.totalAmount());
    }

    @Test
    @DisplayName("PaymentAmount: 음수 금액은 허용하지 않는다")
    void paymentAmountRejectsNegativeAmount() {
        assertThrows(IllegalArgumentException.class,
                () -> PaymentAmount.fromSeatTotalAmount(-1));
    }

    private Payment readyPayment() {
        User user = new User("user@test.com", "password", "테스터", LocalDateTime.now());
        ReservationGroup group = new ReservationGroup(user, NOW, NOW.plusSeconds(300));
        return new Payment(group, 10000, NOW, "order-ready-guard", "KRW");
    }

    private Payment confirmingPayment() {
        Payment payment = readyPayment();
        payment.confirming("pay-key", NOW);
        return payment;
    }

    private Payment cancelingPayment() {
        Payment payment = approvedPayment();
        payment.startCanceling(NOW);
        return payment;
    }

    @Test
    @DisplayName("holdForConfirmReview: CONFIRMING 결제를 CONFIRM_REVIEW 로 격리하고 사유를 기록한다")
    void holdForConfirmReviewFromConfirming() {
        Payment payment = confirmingPayment();

        payment.holdForConfirmReview(PaymentReviewReason.ORDER_ID_MISMATCH);

        assertEquals(PaymentStatus.CONFIRM_REVIEW, payment.getStatus());
        assertEquals(PaymentReviewReason.ORDER_ID_MISMATCH, payment.getReviewReason());
        assertEquals(NOW, payment.getConfirmingAt());
    }

    @Test
    @DisplayName("holdForConfirmReview: CONFIRMING 이 아니면 예외이며 상태·사유를 바꾸지 않는다")
    void holdForConfirmReviewRejectsNonConfirming() {
        Payment ready = readyPayment();
        Payment approved = approvedPayment();

        assertThrows(IllegalStateException.class,
                () -> ready.holdForConfirmReview(PaymentReviewReason.UNKNOWN_PG_STATUS));
        assertThrows(IllegalStateException.class,
                () -> approved.holdForConfirmReview(PaymentReviewReason.UNKNOWN_PG_STATUS));

        assertEquals(PaymentStatus.READY, ready.getStatus());
        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertNull(ready.getReviewReason());
        assertNull(approved.getReviewReason());
    }

    @Test
    @DisplayName("holdForConfirmReview: 사유가 null 이면 CONFIRMING 을 유지한다")
    void holdForConfirmReviewRejectsNullReason() {
        Payment payment = confirmingPayment();

        assertThrows(NullPointerException.class, () -> payment.holdForConfirmReview(null));

        assertEquals(PaymentStatus.CONFIRMING, payment.getStatus());
        assertNull(payment.getReviewReason());
    }

    @Test
    @DisplayName("holdForCancelReview: CANCELING 결제를 CANCEL_REVIEW 로 격리하고 사유를 기록한다")
    void holdForCancelReviewFromCanceling() {
        Payment payment = cancelingPayment();

        payment.holdForCancelReview(PaymentReviewReason.PG_RESPONSE_MISMATCH);

        assertEquals(PaymentStatus.CANCEL_REVIEW, payment.getStatus());
        assertEquals(PaymentReviewReason.PG_RESPONSE_MISMATCH, payment.getReviewReason());
        assertEquals(NOW, payment.getCancelingAt());
    }

    @Test
    @DisplayName("holdForCancelReview: CANCELING 이 아니면 예외이며 상태를 바꾸지 않는다")
    void holdForCancelReviewRejectsNonCanceling() {
        Payment approved = approvedPayment();
        Payment confirming = confirmingPayment();

        assertThrows(IllegalStateException.class,
                () -> approved.holdForCancelReview(PaymentReviewReason.REFUND_NOT_CONFIRMED));
        assertThrows(IllegalStateException.class,
                () -> confirming.holdForCancelReview(PaymentReviewReason.REFUND_NOT_CONFIRMED));

        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals(PaymentStatus.CONFIRMING, confirming.getStatus());
    }

    @Test
    @DisplayName("holdForCancelReview: 사유가 null 이면 CANCELING 을 유지한다")
    void holdForCancelReviewRejectsNullReason() {
        Payment payment = cancelingPayment();

        assertThrows(NullPointerException.class, () -> payment.holdForCancelReview(null));

        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
        assertNull(payment.getReviewReason());
    }

    @Test
    @DisplayName("failFromReview: CONFIRM_REVIEW 결제를 FAILED 로 종결하고 사유는 이력으로 남긴다")
    void failFromReview() {
        Payment payment = confirmingPayment();
        payment.holdForConfirmReview(PaymentReviewReason.UNKNOWN_PG_STATUS);

        payment.failFromReview();

        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        assertEquals(PaymentReviewReason.UNKNOWN_PG_STATUS, payment.getReviewReason());
    }

    @Test
    @DisplayName("failFromReview: CONFIRM_REVIEW 가 아니면(CONFIRMING/CANCEL_REVIEW) 예외")
    void failFromReviewRejectsNonConfirmReview() {
        Payment confirming = confirmingPayment();
        Payment cancelReview = cancelingPayment();
        cancelReview.holdForCancelReview(PaymentReviewReason.PG_RESPONSE_MISMATCH);

        assertThrows(IllegalStateException.class, confirming::failFromReview);
        assertThrows(IllegalStateException.class, cancelReview::failFromReview);

        assertEquals(PaymentStatus.CONFIRMING, confirming.getStatus());
        assertEquals(PaymentStatus.CANCEL_REVIEW, cancelReview.getStatus());
    }

    @Test
    @DisplayName("cancelFromReview: CANCEL_REVIEW 결제를 CANCELED 로 종결하고 취소 시각을 기록한다")
    void cancelFromReview() {
        Payment payment = cancelingPayment();
        payment.holdForCancelReview(PaymentReviewReason.REFUND_NOT_CONFIRMED);
        Instant canceledAt = NOW.plusSeconds(60);

        payment.cancelFromReview(canceledAt);

        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
        assertEquals(canceledAt, payment.getCanceledAt());
    }

    @Test
    @DisplayName("cancelFromReview: CANCEL_REVIEW 가 아니면(CANCELING/CONFIRM_REVIEW) 예외")
    void cancelFromReviewRejectsNonCancelReview() {
        Payment canceling = cancelingPayment();
        Payment confirmReview = confirmingPayment();
        confirmReview.holdForConfirmReview(PaymentReviewReason.ORDER_ID_MISMATCH);

        assertThrows(IllegalStateException.class, () -> canceling.cancelFromReview(NOW));
        assertThrows(IllegalStateException.class, () -> confirmReview.cancelFromReview(NOW));

        assertEquals(PaymentStatus.CANCELING, canceling.getStatus());
        assertNull(canceling.getCanceledAt());
        assertEquals(PaymentStatus.CONFIRM_REVIEW, confirmReview.getStatus());
    }

    @Test
    @DisplayName("cancelFromReview: null 시각이면 CANCEL_REVIEW 를 유지한다")
    void cancelFromReviewRejectsNull() {
        Payment payment = cancelingPayment();
        payment.holdForCancelReview(PaymentReviewReason.PG_RESPONSE_MISMATCH);

        assertThrows(NullPointerException.class, () -> payment.cancelFromReview(null));

        assertEquals(PaymentStatus.CANCEL_REVIEW, payment.getStatus());
        assertNull(payment.getCanceledAt());
    }

    @Test
    @DisplayName("기존 fail()/cancel() 은 REVIEW 상태를 받지 않는다(종결은 전용 메서드로만)")
    void legacyTransitionsRejectReviewStatuses() {
        Payment confirmReview = confirmingPayment();
        confirmReview.holdForConfirmReview(PaymentReviewReason.ORDER_ID_MISMATCH);
        Payment cancelReview = cancelingPayment();
        cancelReview.holdForCancelReview(PaymentReviewReason.PG_RESPONSE_MISMATCH);

        assertThrows(IllegalStateException.class, confirmReview::fail);
        assertThrows(IllegalStateException.class, () -> cancelReview.cancel(NOW));
        assertTrue(confirmReview.getStatus() == PaymentStatus.CONFIRM_REVIEW
                && cancelReview.getStatus() == PaymentStatus.CANCEL_REVIEW);
    }

    @Test
    @DisplayName("멱등키 형식 고정: 취소(사용자 취소·재취소·보정 환불 공통) cancel:{paymentId}, 승인 confirm:{orderId}")
    void idempotencyKeyFormat() {
        // 형식이 바뀌면 배포 전후로 같은 결제의 PG 재호출이 다른 키가 돼 dedupe 되지 않는다.
        // 각 경로가 이 메서드를 쓰는지는 PaymentCancelServiceTest·PaymentRecoveryServiceTest 의 PG 호출 인자 검증이 고정한다.
        assertEquals("cancel:10", Payment.cancelIdempotencyKey(10L));
        assertEquals("confirm:order-1", Payment.confirmIdempotencyKey("order-1"));
    }
}
