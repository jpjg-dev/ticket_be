-- #105 승인 요청(READY -> CONFIRMING) 때 받은 결제키를 저장한다. 보정이 이 키로 PG 를 조회하고, 재진입은 같은 키만 허용한다.
-- PG 검증 전 값이라 유니크를 걸지 않는다. 유니크 컬럼(payment_key)에 넣으면 남의 결제키를 먼저 적어
-- 그 사람의 정상 승인을 유니크 위반으로 막을 수 있다. payment_key 는 PG 응답을 검증한 뒤에만 채운다.
-- 기존 행은 NULL 로 남고 지금처럼 order_id 로 조회한다.
ALTER TABLE payments ADD COLUMN requested_payment_key VARCHAR(200);
