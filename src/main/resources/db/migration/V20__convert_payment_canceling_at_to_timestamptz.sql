-- canceling_at(V10)만 TIMESTAMP WITHOUT TIME ZONE 으로 남아 있어 confirming_at(V4, timestamptz)과 한 SQL 식에서 섞으면
-- timestamp → timestamptz 암묵 변환이 DB 세션 타임존(예: Asia/Seoul +9h)으로 해석돼 순서가 어긋났다
-- (#76 수동 확인 목록 정렬 버그의 근본 원인). 다른 Instant 컬럼과 같이 timestamptz 로 맞춘다.
--
-- 기존 값 해석: 앱(Hibernate 6)은 Instant 를 UTC 오프셋 값으로 바인딩하고, 시간대 없는 컬럼에는 그 UTC 벽시계가 그대로 저장된다.
-- 세션 타임존을 Asia/Seoul 로 둔 통합 테스트에서도 저장·조회한 Instant 가 일치하는 것으로 확인했다(PaymentReviewAdminIntegrationTest).
-- 따라서 JVM/세션 타임존과 무관하게 UTC 로 해석한다.
-- (V4 가 Asia/Seoul 로 해석한 것은 당시 LocalDateTime 을 서비스 타임존 벽시계로 저장했기 때문 — 여기와 다르다.)
ALTER TABLE payments
    ALTER COLUMN canceling_at TYPE TIMESTAMP WITH TIME ZONE USING canceling_at AT TIME ZONE 'UTC';
