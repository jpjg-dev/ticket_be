-- #98 Kafka 감사 파이프라인 제거. Kafka 의 유일한 소비자가 같은 DB 의 payment_event_audit 에 INSERT 만 했고,
-- 상태 전이와 같은 트랜잭션에 남는 payment_outbox_events 가 이미 감사 로그 역할을 한다.
-- 운영 적용 시 데이터 삭제: 아래 3개 테이블의 행과 outbox 의 relay 상태 컬럼 값이 사라진다.
-- main 반영 때 사용자 승인 후 적용한다.
DROP TABLE payment_event_inbox;
DROP TABLE payment_event_audit;
DROP TABLE payment_outbox_requeue_audit;

DROP INDEX idx_payment_outbox_pending;
DROP INDEX idx_payment_outbox_claimable;
DROP INDEX idx_payment_outbox_unresolved_order;
DROP INDEX idx_payment_outbox_published_cleanup;

ALTER TABLE payment_outbox_events
    DROP CONSTRAINT payment_outbox_events_status_check,
    DROP CONSTRAINT payment_outbox_events_retry_count_check,
    DROP CONSTRAINT payment_outbox_events_claim_pair_check,
    DROP COLUMN status,
    DROP COLUMN retry_count,
    DROP COLUMN next_retry_at,
    DROP COLUMN last_error,
    DROP COLUMN claim_token,
    DROP COLUMN claimed_until,
    DROP COLUMN published_at;
