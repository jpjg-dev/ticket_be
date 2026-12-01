-- 결제 금액 스냅샷. 결제 생성 시점에 계산한 부가세·총액을 저장해, 이후 VAT 계산 규칙이 바뀌어도
-- 이미 만든 결제의 승인 검증·환불·이벤트 금액이 달라지지 않게 한다.
-- amount 는 좌석 합계(부가세 제외), total_amount 는 PG 승인·취소에 쓰는 금액이다.
ALTER TABLE payments
    ADD COLUMN vat_amount   INTEGER,
    ADD COLUMN total_amount INTEGER;

-- 기존 행 채우기. PaymentAmount.fromSeatTotalAmount 와 같은 규칙(10%, 원 단위 반올림):
-- vat = (amount * 10 + 50) / 100 (정수 나눗셈, amount >= 0 이라 버림 = Java long 나눗셈과 같다).
UPDATE payments
   SET vat_amount   = ((amount::BIGINT * 10 + 50) / 100)::INTEGER,
       total_amount = amount + ((amount::BIGINT * 10 + 50) / 100)::INTEGER;

ALTER TABLE payments
    ALTER COLUMN vat_amount SET NOT NULL,
    ALTER COLUMN total_amount SET NOT NULL,
    ADD CONSTRAINT payments_total_amount_check CHECK (total_amount = amount + vat_amount),
    ADD CONSTRAINT payments_vat_amount_check CHECK (vat_amount >= 0);
