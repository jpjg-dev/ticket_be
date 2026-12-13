package com.jipi.ticket_ledger.payment.application.port.out;

/**
 * PG 가 요청한 결제가 존재하지 않는다고 명확히 답했다. 인증 오류·요청 제한·서버 오류·타임아웃·해석할 수 없는 응답은
 * 여기에 넣지 않는다(결과 불명).
 */
public class PaymentGatewayPaymentNotFoundException extends PaymentGatewayRejectedException {

    public PaymentGatewayPaymentNotFoundException(String message, Throwable cause) {
        super(message, cause);
    }
}
