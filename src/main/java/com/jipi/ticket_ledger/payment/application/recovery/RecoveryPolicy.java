package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPayment;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;

import java.time.Duration;
import java.time.Instant;

/**
 * CONFIRMING 회색지대 보정의 결정 로직. 순수 함수만 담아 트랜잭션/외부호출과 분리한다.
 */
final class RecoveryPolicy {

    private RecoveryPolicy() {
    }

    /**
     * 스냅샷과 PG 조회 결과로 어떤 조치를 취할지 결정한다(부수효과 없음).
     * <ul>
     *   <li>저장된 결제키로 조회했는데 다른 주문의 결제 → PG 상태와 무관하게 FAIL({@link #isAnotherOrdersPayment})</li>
     *   <li>PG 처리 중(READY/IN_PROGRESS/WAITING_FOR_DEPOSIT) → RETRY_LATER</li>
     *   <li>PG 최종 실패/취소(ABORTED/EXPIRED/CANCELED) → FAIL</li>
     *   <li>알 수 없는 PG 상태 → HOLD_MANUAL(UNKNOWN_PG_STATUS)</li>
     *   <li>DONE + orderId 불일치(저장된 결제키가 없는 기존 행의 orderId 조회) → HOLD_MANUAL(ORDER_ID_MISMATCH)</li>
     *   <li>DONE + orderId 일치 + 금액/통화 불일치 → HOLD_MANUAL(PG_AMOUNT_MISMATCH). 우리 계산과 PG 기록이 어긋난 건은
     *       자동 환불로 덮지 않고 CONFIRM_REVIEW 로 격리해 사람이 원인(가격 버그·PG 데이터)을 보고 종결한다.</li>
     *   <li>DONE + 전 필드 일치 + 좌석 보류 유효 → APPROVE. 보류 시간(expiresAt)이 지났어도 승인 요청 진입(CONFIRMING) 뒤라
     *       좌석이 보호되므로 승인한다(ReservationGroup.isSeatHoldIntact).</li>
     *   <li>DONE + 전 필드 일치 + 좌석이 실제로 HELD 가 아님 → REFUND_THEN_FAIL(SEAT_UNAVAILABLE). CONFIRMING 은 만료에서
     *       보호되므로 정상 흐름에선 나오지 않는 방어 분기다.</li>
     * </ul>
     */
    static RecoveryDecision decide(RecoverySnapshot snapshot, PaymentGatewayPayment lookup) {
        if (isAnotherOrdersPayment(snapshot, lookup)) {
            return RecoveryDecision.fail();
        }

        switch (lookup.state()) {
            case PENDING -> {
                return RecoveryDecision.retryLater();
            }
            case FAILED, CANCELED -> {
                return RecoveryDecision.fail();
            }
            case UNKNOWN -> {
                return RecoveryDecision.holdManual(PaymentReviewReason.UNKNOWN_PG_STATUS);
            }
            case APPROVED -> {
                // 승인 상태만 아래의 주문·금액·통화·좌석 검증을 계속한다.
            }
        }

        if (!snapshot.orderId().equals(lookup.orderId())) {
            return RecoveryDecision.holdManual(PaymentReviewReason.ORDER_ID_MISMATCH);
        }

        boolean amountMatch = snapshot.expectedAmount().equals(lookup.totalAmount());
        boolean currencyMatch = snapshot.currency().equals(lookup.currency());
        if (!amountMatch || !currencyMatch) {
            return RecoveryDecision.holdManual(PaymentReviewReason.PG_AMOUNT_MISMATCH);
        }

        if (snapshot.reservationHeld()) {
            return RecoveryDecision.approve();
        }
        return RecoveryDecision.refundThenFail("SEAT_UNAVAILABLE");
    }

    /**
     * 저장된 결제키가 다른 주문의 결제인가(#105). 우리 주문은 저장된 키로만 승인을 요청하고 PG 결제의 주문번호는 바뀌지 않으므로,
     * 이 키로 우리 주문이 승인됐을 수 없다. 그래서 우리 결제만 실패로 끝내고 좌석을 푼다.
     * 그 결제는 다른 사람의 것이므로 <b>취소·환불하지 않는다</b>. PG 응답이 요청한 키의 결제가 아니면 판단하지 않는다.
     */
    static boolean isAnotherOrdersPayment(RecoverySnapshot snapshot, PaymentGatewayPayment lookup) {
        return snapshot.requestedPaymentKey() != null
                && snapshot.requestedPaymentKey().equals(lookup.paymentKey())
                && lookup.orderId() != null
                && !snapshot.orderId().equals(lookup.orderId());
    }

    /**
     * PG 조회가 "존재하지 않는 결제"라고 답했을 때 실패로 끝내도 되는가(#105).
     * 승인 타임아웃 직후라면 아직 처리 중일 수 있고, 토스 문서는 승인 전 결제가 조회되는지 정하지 않는다. 그래서 조회 404 하나로는
     * 끝내지 않고 다음 중 하나가 더 있어야 한다.
     * <ul>
     *   <li>승인 API 도 같은 키를 존재하지 않는 결제라고 거절했다</li>
     *   <li>승인 요청 후 결제 유효 시간이 지나 더는 승인될 수 없다</li>
     * </ul>
     * 저장된 결제키가 없는 기존 행은 어떤 키로 승인을 요청했는지 알 수 없어 끝내지 않는다.
     */
    static boolean canFailAsNotFound(RecoverySnapshot snapshot, boolean confirmRejectedAsNotFound,
                                     Instant now, Duration failAfter) {
        if (snapshot.requestedPaymentKey() == null) {
            return false;
        }
        return confirmRejectedAsNotFound || !now.isBefore(snapshot.confirmingAt().plus(failAfter));
    }

}
