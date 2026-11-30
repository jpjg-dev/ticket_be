package com.jipi.ticket_ledger.seat.application.cache;

import com.jipi.ticket_ledger.seat.application.model.SeatLayoutResponse;

import java.util.Optional;

/**
 * 회차 좌석 레이아웃 캐시 포트. 구현은 Redis(Cache-Aside, 공연 상세 캐시와 같은 방식).
 * 조회·저장 실패는 EventCacheAccessException 으로 던져 CacheAsideLoader 가 DB 로 폴백하게 한다.
 */
public interface SeatLayoutCache {

    Optional<SeatLayoutResponse> find(Long scheduleId);

    void put(Long scheduleId, SeatLayoutResponse layout);

    /** 레이아웃 변경 시 무효화. 트랜잭션 안에서 부르면 커밋 후에 지워진다(transaction-aware 캐시). */
    void evict(Long scheduleId);
}
