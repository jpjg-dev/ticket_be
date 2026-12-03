package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPayment;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;

/**
 * CONFIRMING 회색지대 보정의 결정 로직. 순수 함수만 담아 트랜잭션/외부호출과 분리한다.
 */
final class RecoveryPolicy {

    private RecoveryPolicy() {
    }

    /**
     * 스냅샷과 PG 조회 결과로 어떤 조치를 취할지 결정한다(부수효과 없음).
     * <ul>
     *   <li>PG 처리 중(READY/IN_PROGRESS/WAITING_FOR_DEPOSIT) → RETRY_LATER</li>
     *   <li>PG 최종 실패/취소(ABORTED/EXPIRED/CANCELED) → FAIL</li>
     *   <li>알 수 없는 PG 상태 → HOLD_MANUAL(UNKNOWN_PG_STATUS)</li>
     *   <li>DONE + orderId 불일치 → HOLD_MANUAL(ORDER_ID_MISMATCH)</li>
     *   <li>DONE + orderId 일치 + 금액/통화 불일치 → HOLD_MANUAL(PG_AMOUNT_MISMATCH). 우리 계산과 PG 기록이 어긋난 건은
     *       자동 환불로 덮지 않고 CONFIRM_REVIEW 로 격리해 사람이 원인(가격 버그·PG 데이터)을 보고 종결한다.</li>
     *   <li>DONE + 전 필드 일치 + 좌석 보류 유효 → APPROVE. 보류 시간(expiresAt)이 지났어도 승인 요청 진입(CONFIRMING) 뒤라
     *       좌석이 보호되므로 승인한다(ReservationGroup.isSeatHoldIntact).</li>
     *   <li>DONE + 전 필드 일치 + 좌석이 실제로 HELD 가 아님 → REFUND_THEN_FAIL(SEAT_UNAVAILABLE). CONFIRMING 은 만료에서
     *       보호되므로 정상 흐름에선 나오지 않는 방어 분기다.</li>
     * </ul>
     */
    static RecoveryDecision decide(RecoverySnapshot snapshot, PaymentGatewayPayment lookup) {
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

}
