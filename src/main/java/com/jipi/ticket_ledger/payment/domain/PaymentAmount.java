package com.jipi.ticket_ledger.payment.domain;

public record PaymentAmount(
        Integer seatTotalAmount,
        Integer vatAmount,
        Integer totalAmount
) {
    private static final int VAT_RATE_PERCENT = 10;
    private static final int ROUNDING_HALF_UNIT = 50;
    private static final int PERCENT_DENOMINATOR = 100;

    // 저장값을 감쌀 때도(Payment.paymentAmount) 총액 = 좌석 합계 + 부가세가 깨진 객체를 만들지 않는다.
    public PaymentAmount {
        if (seatTotalAmount == null || vatAmount == null || totalAmount == null) {
            throw new IllegalArgumentException("결제 금액·부가세·총액은 필수입니다.");
        }
        if ((long) seatTotalAmount + vatAmount != totalAmount) {
            throw new IllegalArgumentException("총액은 결제 금액과 부가세의 합이어야 합니다.");
        }
    }

    public static PaymentAmount fromSeatTotalAmount(Integer seatTotalAmount) {
        if (seatTotalAmount == null) {
            throw new IllegalArgumentException("결제 금액은 필수입니다.");
        }
        if (seatTotalAmount < 0) {
            throw new IllegalArgumentException("결제 금액은 음수일 수 없습니다.");
        }

        int vatAmount = calculateVatAmount(seatTotalAmount);
        return new PaymentAmount(
                seatTotalAmount,
                vatAmount,
                Math.addExact(seatTotalAmount, vatAmount)
        );
    }

    private static int calculateVatAmount(int seatTotalAmount) {
        long vatNumerator = (long) seatTotalAmount * VAT_RATE_PERCENT + ROUNDING_HALF_UNIT;
        return Math.toIntExact(vatNumerator / PERCENT_DENOMINATOR);
    }
}
