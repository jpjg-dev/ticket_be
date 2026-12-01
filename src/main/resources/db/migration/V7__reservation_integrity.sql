-- 예약 무결성.
-- 1) 한 좌석에 활성(PENDING/CONFIRMED) 예약은 하나뿐. 'PENDING'·'CONFIRMED' 는 ReservationStatus 의 STRING 저장값이다.
--    좌석 상태(Seat.version 낙관락)와 Redis 락 위에 두는 DB 최종 방어선이다. Redis 락을 잃은 경합에서는 IDENTITY 로
--    예약 INSERT 가 즉시 나가므로 낙관락 예외보다 이 제약 위반이 먼저 날 수 있고, SeatReservationCoordinator 가
--    이 제약 위반만 골라 좌석 락 경합(SeatLockBusyException)으로 바꾼다.
CREATE UNIQUE INDEX uk_reservations_active_seat ON reservations (seat_id) WHERE status IN ('PENDING', 'CONFIRMED');

-- 2) 예약·결제는 항상 예매 묶음에 속한다.
ALTER TABLE reservations ALTER COLUMN reservation_group_id SET NOT NULL;
ALTER TABLE payments ALTER COLUMN reservation_group_id SET NOT NULL;

-- 3) 소유자·만료 시각은 reservation_groups 가 가진다. 예약 행의 사본은 읽는 코드가 없어 삭제한다(reserved_at 은 유지).
ALTER TABLE reservations DROP COLUMN user_id;
ALTER TABLE reservations DROP COLUMN expires_at;
