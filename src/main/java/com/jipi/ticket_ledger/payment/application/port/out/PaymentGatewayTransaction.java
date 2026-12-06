package com.jipi.ticket_ledger.payment.application.port.out;

/**
 * PG 거래 기록 한 행(#101 거래 대사).
 * <p>
 * 결제(Payment) 하나에 승인·취소·부분취소가 각각 별도 거래 행으로 쌓이고, 같은 paymentKey 의 행은 transactionKey 로 구분한다.
 * 상태 문자열 해석은 어댑터({@link #state()})가 맡아 서비스에 PG 상태 문자열이 흩어지지 않게 한다.
 */
public interface PaymentGatewayTransaction {

    /** 거래 고유 키. 다음 페이지 조회 커서(startingAfter)로도 쓴다. */
    String transactionKey();

    String paymentKey();

    String orderId();

    /** PG 원본 상태 문자열(결과 기록용). 판정에는 {@link #state()} 를 쓴다. */
    String status();

    PaymentGatewayState state();

    /** 부분 취소 행인지. state() 는 전액·부분 취소를 모두 CANCELED 로 묶으므로 따로 묻는다. */
    boolean partialCancel();

    /** 거래 금액. 취소 행의 부호는 PG 문서에 명시가 없어 판정에서는 절대값을 쓴다. */
    Long amount();

    String currency();
}
