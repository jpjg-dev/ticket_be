BEGIN;

CREATE TEMP TABLE target_load_test_group_ids (
    id BIGINT PRIMARY KEY
) ON COMMIT DROP;

CREATE TEMP TABLE target_load_test_payment_ids (
    id BIGINT PRIMARY KEY
) ON COMMIT DROP;

WITH target_schedule AS (
    SELECT s.id
    FROM schedules s
    JOIN events e ON e.id = s.event_id
    WHERE e.title = 'PERF_LOAD_TEST_EVENT'
),
target_seats AS (
    SELECT seat.id
    FROM seats seat
    JOIN target_schedule schedule ON schedule.id = seat.schedule_id
    WHERE seat.seat_number LIKE 'LOAD-%'
)
INSERT INTO target_load_test_group_ids (id)
SELECT DISTINCT reservation.reservation_group_id
FROM reservations reservation
JOIN target_seats seat ON seat.id = reservation.seat_id
WHERE reservation.reservation_group_id IS NOT NULL;

INSERT INTO target_load_test_payment_ids (id)
SELECT payment.id
FROM payments payment
JOIN target_load_test_group_ids reservation_group
  ON reservation_group.id = payment.reservation_group_id;

DELETE FROM payment_outbox_requeue_audit requeue_audit
USING target_load_test_payment_ids payment
WHERE requeue_audit.payment_id = payment.id;

-- V8 부터 감사 테이블 payment_id 는 payments FK. 부하테스트 중 수동 종결된 결제의 감사 행도 함께 지운다.
DELETE FROM payment_manual_resolution_audit resolution_audit
USING target_load_test_payment_ids payment
WHERE resolution_audit.payment_id = payment.id;

DELETE FROM payment_event_inbox inbox
USING target_load_test_payment_ids payment
WHERE inbox.payment_id = payment.id;

DELETE FROM payment_event_audit audit
USING target_load_test_payment_ids payment
WHERE audit.payment_id = payment.id;

DELETE FROM payment_outbox_events outbox
USING target_load_test_payment_ids payment
WHERE outbox.payment_id = payment.id;

DELETE FROM payments payment
USING target_load_test_payment_ids target
WHERE payment.id = target.id;

WITH target_schedule AS (
    SELECT s.id
    FROM schedules s
    JOIN events e ON e.id = s.event_id
    WHERE e.title = 'PERF_LOAD_TEST_EVENT'
),
target_seats AS (
    SELECT seat.id
    FROM seats seat
    JOIN target_schedule schedule ON schedule.id = seat.schedule_id
    WHERE seat.seat_number LIKE 'LOAD-%'
)
DELETE FROM reservations reservation
USING target_seats seat
WHERE reservation.seat_id = seat.id;

DELETE FROM reservation_groups reservation_group
USING target_load_test_group_ids target
WHERE reservation_group.id = target.id;

WITH target_schedule AS (
    SELECT s.id
    FROM schedules s
    JOIN events e ON e.id = s.event_id
    WHERE e.title = 'PERF_LOAD_TEST_EVENT'
)
UPDATE seats seat
SET status = 'AVAILABLE'
FROM target_schedule schedule
WHERE seat.schedule_id = schedule.id
  AND seat.seat_number LIKE 'LOAD-%';

COMMIT;

SELECT
    s.id AS schedule_id,
    COUNT(seat.id) AS total_load_seats,
    COUNT(*) FILTER (WHERE seat.status = 'AVAILABLE') AS available_load_seats,
    MIN(seat.id) AS min_seat_id,
    MAX(seat.id) AS max_seat_id
FROM schedules s
JOIN events e ON e.id = s.event_id
JOIN seats seat ON seat.schedule_id = s.id
WHERE e.title = 'PERF_LOAD_TEST_EVENT'
  AND seat.seat_number LIKE 'LOAD-%'
GROUP BY s.id
ORDER BY s.id;
