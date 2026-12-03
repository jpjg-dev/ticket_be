-- 수동 확인 사유에 PG_AMOUNT_MISMATCH 추가(#88). 보정이 PG 승인(DONE) 건의 금액/통화 불일치를 자동 환불 대신
-- CONFIRM_REVIEW 로 격리할 때 쓴다. 값 목록은 PaymentReviewReason.values() 와 같아야 한다
-- (PaymentManualReviewMigrationIntegrationTest 가 대조).
ALTER TABLE payments DROP CONSTRAINT payments_review_reason_check;
ALTER TABLE payments
    ADD CONSTRAINT payments_review_reason_check
        CHECK (review_reason IN ('ORDER_ID_MISMATCH', 'UNKNOWN_PG_STATUS', 'PG_RESPONSE_MISMATCH',
                                 'REFUND_NOT_CONFIRMED', 'PG_AMOUNT_MISMATCH'));
