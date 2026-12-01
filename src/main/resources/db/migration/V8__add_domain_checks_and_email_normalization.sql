-- 도메인 값 CHECK·이메일 정규화·감사 FK.
-- enum 목록은 Java enum 의 STRING 저장값과 같아야 한다(DomainCheckConstraintMigrationTest 가 values() 와 대조).

-- 사용자: 역할·상태, 이메일은 소문자(가입·로그인 등 모든 진입점이 User.normalizeEmail 로 trim + 소문자 변환).
-- 기존 행은 먼저 정규화한다. 대소문자만 다른 중복이 있으면 users_email_key 위반으로 마이그레이션이 실패한다(사람이 정리).
UPDATE users SET email = lower(trim(email)) WHERE email <> lower(trim(email));
ALTER TABLE users
    ADD CONSTRAINT users_role_check CHECK (role IN ('ROLE_ADMIN', 'ROLE_USER')),
    ADD CONSTRAINT users_status_check CHECK (status IN ('ACTIVE', 'DORMANT', 'WITHDRAWN')),
    ADD CONSTRAINT users_email_lowercase_check CHECK (email = lower(email));

-- 좌석: 상태, 가격은 0 이상.
ALTER TABLE seats
    ADD CONSTRAINT seats_status_check CHECK (status IN ('AVAILABLE', 'HELD', 'BOOKED')),
    ADD CONSTRAINT seats_price_check CHECK (price >= 0);

-- 회차: 종료가 시작보다 뒤.
ALTER TABLE schedules
    ADD CONSTRAINT schedules_end_after_start_check CHECK (end_at > start_at);

-- 예매 묶음·예약: 상태.
ALTER TABLE reservation_groups
    ADD CONSTRAINT reservation_groups_status_check CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELED', 'EXPIRED'));
ALTER TABLE reservations
    ADD CONSTRAINT reservations_status_check CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELED', 'EXPIRED'));

-- 결제: 좌석 합계는 양수(0원 결제는 PG 승인 대상이 아니다).
ALTER TABLE payments
    ADD CONSTRAINT payments_amount_check CHECK (amount > 0);

-- Outbox: payload 해시는 항상 기록한다(감사 기록과 payload 대조, 정리 조건).
ALTER TABLE payment_outbox_events ALTER COLUMN payload_hash SET NOT NULL;

-- 결제 감사 테이블 → payments FK. admin_user_id 와 requeue_audit.event_id 는 FK 를 걸지 않는다
-- (관리자 계정 정리·outbox 이벤트 보존 기간 정리와 감사 기록 보존을 분리).
ALTER TABLE payment_manual_resolution_audit
    ADD CONSTRAINT fk_payment_manual_resolution_audit_payment FOREIGN KEY (payment_id) REFERENCES payments (id);
ALTER TABLE payment_outbox_requeue_audit
    ADD CONSTRAINT fk_payment_outbox_requeue_audit_payment FOREIGN KEY (payment_id) REFERENCES payments (id);
