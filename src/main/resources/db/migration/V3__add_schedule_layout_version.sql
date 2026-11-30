-- 좌석 배치(레이아웃) 버전. 좌석 응답을 캐시되는 레이아웃(좌석번호·등급·가격)과 실시간 잔여석 id 로 나누면서,
-- 클라이언트가 가진 레이아웃이 최신인지 비교하는 값으로 쓴다(잔여석 응답에도 함께 내려간다).
-- 좌석 추가·삭제·등급/가격 변경처럼 레이아웃이 바뀌면 Schedule.bumpLayoutVersion() 으로 올리고 레이아웃 캐시를 비운다
-- (SeatLayoutCommandService.changeLayout).
ALTER TABLE schedules
    ADD COLUMN layout_version BIGINT NOT NULL DEFAULT 1;
