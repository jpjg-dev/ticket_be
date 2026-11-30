package com.jipi.ticket_ledger.seat.application;

import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.event.domain.ScheduleRepository;
import com.jipi.ticket_ledger.seat.application.cache.SeatLayoutCache;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 좌석 레이아웃 변경 경로. <b>좌석 추가·삭제·등급/가격 변경처럼 레이아웃이 바뀌는 모든 기능은 같은 트랜잭션에서
 * {@link #changeLayout(Long)} 을 호출해야 한다</b> — 레이아웃 버전을 올리고 캐시를 비운다.
 * 아직 관리자 "레이아웃 편집" API 는 없고, 이 메서드가 그 진입점이다.
 * <p>
 * 캐시는 transaction-aware 라 evict 가 커밋 후에 실행된다(커밋 전 다른 요청이 옛 레이아웃을 다시 채우는 창을 줄임).
 * 그래도 커밋 직전에 읽은 옛 값이 evict 뒤에 쓰이는 경합은 남을 수 있으며, 그 경우 클라이언트는 잔여석 응답의
 * layoutVersion 과 레이아웃의 버전이 달라 다시 요청하고, 최악에도 캐시 TTL(cache.seat.layout.ttl) 안에 수렴한다.
 * 좌석 판매 정합성은 레이아웃 캐시와 무관하다 — 예약 시점의 Redis 락 + 낙관적 락이 최종 방어선이다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SeatLayoutCommandService {

    private final ScheduleRepository scheduleRepository;
    private final SeatLayoutCache seatLayoutCache;

    @Transactional
    public long changeLayout(Long scheduleId) {
        Schedule schedule = scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new EntityNotFoundException("회차를 찾을 수 없습니다."));
        schedule.bumpLayoutVersion();
        seatLayoutCache.evict(scheduleId);
        log.info("event=SEAT_LAYOUT_CHANGED scheduleId={} layoutVersion={}", scheduleId, schedule.getLayoutVersion());
        return schedule.getLayoutVersion();
    }
}
