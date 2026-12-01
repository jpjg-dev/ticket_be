package com.jipi.ticket_ledger.payment.application;

import com.jipi.ticket_ledger.payment.application.cancel.PaymentCancelService;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmService;
import com.jipi.ticket_ledger.payment.application.model.PaymentStatusResult;
import com.jipi.ticket_ledger.payment.application.model.ReadyPaymentResult;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
@RequiredArgsConstructor
public class PaymentService {

    private final PaymentPreparationService paymentPreparationService;
    private final PaymentQueryService paymentQueryService;
    private final PaymentFailureService paymentFailureService;
    private final PaymentViewQueryService paymentViewQueryService;
    private final PaymentConfirmService paymentConfirmService;
    private final PaymentCancelService paymentCancelService;

    public Payment readyPayment(Long reservationGroupId, Long requesterUserId) {
        return paymentPreparationService.readyPayment(reservationGroupId, requesterUserId);
    }

    public ReadyPaymentResult readyPaymentResult(Long reservationGroupId, Long requesterUserId) {
        Payment payment = paymentPreparationService.readyPayment(reservationGroupId, requesterUserId);
        return paymentViewQueryService.getReadyPayment(payment.getId());
    }

    public List<Reservation> getReservationsForPayment(Payment payment) {
        return paymentQueryService.getReservations(payment);
    }

    public Payment getPaymentStatus(Long paymentId) {
        return paymentQueryService.getPayment(paymentId);
    }

    public PaymentStatusResult getPaymentStatusResult(Long paymentId, Long requesterUserId) {
        return paymentViewQueryService.getPaymentStatus(paymentId, requesterUserId);
    }

    // 승인 흐름 자체(소유자 검증 없음). 외부 진입점은 confirmPaymentResult 뿐이라 같은 패키지(테스트)에서만 쓰도록 닫아 둔다.
    Payment confirmPayment(String paymentKey, String orderId, Integer amount) {
        return paymentConfirmService.confirm(paymentKey, orderId, amount);
    }

    /**
     * 결제 승인 API 진입점. 요청자가 주문(결제) 소유자인지 <b>가장 먼저</b> 확인한다 — 불일치면 403 이고,
     * 승인 회로 진입·CONFIRMING 기록·PG 호출, 그리고 호출 측의 실패 후 동기 재조회 경로까지 아무것도 타지 않는다.
     */
    public PaymentStatusResult confirmPaymentResult(String paymentKey, String orderId, Integer amount, Long requesterUserId) {
        paymentQueryService.verifyOrderOwner(orderId, requesterUserId);
        Payment payment = paymentConfirmService.confirm(paymentKey, orderId, amount);
        return paymentViewQueryService.getPaymentStatus(payment.getId());
    }

    public PaymentStatusResult paymentStatusResult(Long paymentId) {
        return paymentViewQueryService.getPaymentStatus(paymentId);
    }

    public void failPayment(Long paymentId) {
        paymentFailureService.failPayment(paymentId);
    }

    // 결제취소 — CANCELING durable 회색지대를 경유하는 취소 오케스트레이션에 위임한다.
    // 반환: 확정 시 CANCELED, PG 미확정 시 CANCELING(호출자가 "취소 처리 중"을 구분할 수 있게).
    public PaymentStatus cancelPayment(Long paymentId, String cancelReason, Long requesterUserId) {
        return paymentCancelService.cancel(paymentId, cancelReason, requesterUserId);
    }

}
