-- 예약 조회 인덱스 (#82). 실측(PostgreSQL 18, 예약 100만·그룹 50만·사용자 10만, warm): 근거는 이슈 #82 실측 댓글과
-- docs/performance/reservation-lookup-indexes.md.
--
-- 1) 그룹의 예약 조회 findByReservationGroupIdWithSeat(결제 ready/confirm/cancel·만료): Seq Scan 25.6ms → Index Scan 0.036ms
CREATE INDEX idx_reservations_reservation_group_id ON reservations (reservation_group_id);

-- 2) 마이페이지 사용자별 예약·결제 조회: Hash Join + Seq Scan 61ms → Index Scan 0.069ms
CREATE INDEX idx_reservation_groups_user_id ON reservation_groups (user_id);

-- 3) 만료 스케줄러 후보(PENDING, expires_at <= now, expires_at·id 순): Seq Scan 17.2ms → Index Only Scan 0.10ms.
--    PENDING 은 잠깐 머무는 상태라 부분 인덱스가 작다(실측 16kB). 'PENDING' 은 ReservationGroupStatus.PENDING 의
--    STRING 저장값이며, 만료 후보 JPQL 도 상수 비교라 SQL 리터럴로 들어가 이 조건과 맞는다.
CREATE INDEX idx_reservation_groups_pending_expires ON reservation_groups (expires_at, id) WHERE status = 'PENDING';

-- 제외: reservations(seat_id) — seat_id 로 조회하는 쿼리가 없다(가용성은 seats.status).
--       refresh_tokens(user_id) — 조회는 jti UNIQUE 인덱스로 처리된다. 사용자별 일괄 revoke(#83) 도입 시 다시 판단.
-- 운영 DB 는 새로 만들 예정이라 CONCURRENTLY 는 쓰지 않는다.
