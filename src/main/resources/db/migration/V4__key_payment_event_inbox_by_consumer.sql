-- Kafka Inbox 를 소비자(consumer)별로 구분한다. 같은 결제 이벤트(같은 Kafka record)를 여러 소비자가 각자 읽고
-- 각자 중복 제거할 수 있도록, UNIQUE 제약을 복합 유니크 (consumer_name, event_id) / (consumer_name, topic, partition, offset) 으로 바꾼다.
-- 기본 키는 그대로 대리키 id(BIGINT identity)다.
--
-- consumer_name 은 Kafka group id 가 아니라 소비자 코드가 소유한 고정 이름이다(감사 소비자 = 'payment-audit').
-- group id 는 배포 설정이라 offset 을 처음부터 다시 읽을 때(-v2 등)나 테스트에서 바뀔 수 있는데, 그때 Inbox 의 정체성까지
-- 바뀌면 이미 처리한 이벤트를 다시 처리하게 된다. Inbox 의 "누가 처리했는가" 는 설정이 아니라 코드의 책임으로 둔다.
--
-- 기존 행은 모두 감사 소비자가 쓴 것이므로 'payment-audit' 로 채운 뒤 기본값을 지운다(새 행은 소비자 이름을 반드시 명시).
ALTER TABLE payment_event_inbox
    ADD COLUMN consumer_name VARCHAR(100) NOT NULL DEFAULT 'payment-audit';

ALTER TABLE payment_event_inbox
    ALTER COLUMN consumer_name DROP DEFAULT;

ALTER TABLE payment_event_inbox
    DROP CONSTRAINT payment_event_inbox_event_id_key,
    DROP CONSTRAINT payment_event_inbox_record_key;

ALTER TABLE payment_event_inbox
    ADD CONSTRAINT payment_event_inbox_consumer_event_key UNIQUE (consumer_name, event_id),
    ADD CONSTRAINT payment_event_inbox_consumer_record_key
        UNIQUE (consumer_name, topic, record_partition, record_offset);
