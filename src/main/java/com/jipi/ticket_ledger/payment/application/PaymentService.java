package com.jipi.ticket_ledger.payment.application;

import com.jipi.ticket_ledger.payment.application.cancel.PaymentCancelService;
import com.jipi.ticket_ledger.payment.application.confirm.ConfirmingPaymentKeyMismatchException;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmService;
import com.jipi.ticket_ledger.payment.application.model.PaymentStatusResult;
import com.jipi.ticket_ledger.payment.application.model.ReadyPaymentResult;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayException;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPaymentNotFoundException;
import com.jipi.ticket_ledger.payment.application.recovery.PaymentRecoveryService;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 결제 API 퍼사드. 컨트롤러가 쓰는 진입점만 둔다(준비·승인·상태 조회·취소). 모든 진입점은 결제 소유자를 확인한다.
 */
@Service
@RequiredArgsConstructor
public class PaymentService {

    private final PaymentPreparationService paymentPreparationService;
    private final PaymentQueryService paymentQueryService;
    private final PaymentConfirmService paymentConfirmService;
    private final PaymentCancelService paymentCancelService;
    private final PaymentRecoveryService paymentRecoveryService;

    public ReadyPaymentResult readyPaymentResult(Long reservationGroupId, Long requesterUserId) {
        Payment payment = paymentPreparationService.readyPayment(reservationGroupId, requesterUserId);
        return paymentQueryService.getReadyPaymentResult(payment.getId());
    }

    /**
     * 결제 승인 API 진입점. 요청자가 주문(결제) 소유자인지 <b>가장 먼저</b> 확인한다 — 불일치면 403 이고,
     * 승인 회로 진입·CONFIRMING 기록·PG 호출, 그리고 실패 후 동기 재조회까지 아무것도 타지 않는다.
     * <p>
     * 승인 도중 회색지대(통신 끊김/검증 실패 등)로 결제가 CONFIRMING 에 남았을 수 있으면 동기 재조회로 최종 확인을 시도한다.
     * CONFIRMING 이 아니면(confirm 진입 전 정상 비즈니스 거절: 만료/금액 등) 원래 예외를 그대로 던진다.
     */
    public PaymentStatusResult confirmPaymentResult(String paymentKey, String orderId, Integer amount, Long requesterUserId) {
        paymentQueryService.verifyOrderOwner(orderId, requesterUserId);
        try {
            Payment payment = paymentConfirmService.confirm(paymentKey, orderId, amount);
            return paymentQueryService.getPaymentStatusResult(payment.getId());
        } catch (ConfirmingPaymentKeyMismatchException e) {
            // 다른 결제키의 재진입은 이 요청이 만든 회색지대가 아니다. PG 를 조회하지 않고 그대로 거절한다(#105).
            throw e;
        } catch (PaymentGatewayException | IllegalStateException e) {
            // 승인 API 자체가 "없는 결제"라고 답했는지를 넘겨, 보정이 유효 시간을 기다리지 않고 끝낼 수 있게 한다.
            PaymentRecoveryService.SyncReconcileResult result = paymentRecoveryService.reconcileConfirmingPaymentByOrderId(
                    orderId, e instanceof PaymentGatewayPaymentNotFoundException);
            if (!result.handled()) {
                throw e;
            }
            // 동기 재조회로 해소됐으면 그 상태를, 아직 PG 가 응답 못 하면 CONFIRMING 을 반환하고 보정 스케줄러에 위임한다.
            // 상태 조회 API 와 같은 진입점(소유자 확인 포함)을 쓴다 — 여기까지 왔다면 소유자 확인은 이미 통과했다.
            return paymentQueryService.getPaymentStatusResult(result.paymentId(), requesterUserId);
        }
    }

    /** 결제 상태 조회. 소유자가 아니면 403. */
    public PaymentStatusResult getPaymentStatusResult(Long paymentId, Long requesterUserId) {
        return paymentQueryService.getPaymentStatusResult(paymentId, requesterUserId);
    }

    // 결제취소 — CANCELING durable 회색지대를 경유하는 취소 오케스트레이션에 위임한다.
    // 반환: 확정 시 CANCELED, PG 미확정 시 CANCELING(호출자가 "취소 처리 중"을 구분할 수 있게).
    public PaymentStatus cancelPayment(Long paymentId, String cancelReason, Long requesterUserId) {
        return paymentCancelService.cancel(paymentId, cancelReason, requesterUserId);
    }
}
