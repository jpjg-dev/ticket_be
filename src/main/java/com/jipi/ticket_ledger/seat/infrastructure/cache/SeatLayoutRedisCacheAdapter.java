package com.jipi.ticket_ledger.seat.infrastructure.cache;

import com.jipi.ticket_ledger.event.application.cache.EventCacheAccessException;
import com.jipi.ticket_ledger.seat.application.cache.SeatLayoutCache;
import com.jipi.ticket_ledger.seat.application.model.SeatLayoutResponse;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 좌석 레이아웃 Redis 캐시. 공연 캐시와 같은 CacheManager·Redis Circuit Breaker 를 쓰고,
 * 실패는 EventCacheAccessException 으로 감싸 CacheAsideLoader 가 DB 로 폴백하게 한다.
 */
@Component
public class SeatLayoutRedisCacheAdapter implements SeatLayoutCache {

    private final CacheManager cacheManager;
    private final CircuitBreaker readCircuitBreaker;
    private final CircuitBreaker writeCircuitBreaker;

    public SeatLayoutRedisCacheAdapter(
            CacheManager cacheManager,
            @Qualifier("eventRedisCacheReadCircuitBreaker") CircuitBreaker readCircuitBreaker,
            @Qualifier("eventRedisCacheWriteCircuitBreaker") CircuitBreaker writeCircuitBreaker
    ) {
        this.cacheManager = cacheManager;
        this.readCircuitBreaker = readCircuitBreaker;
        this.writeCircuitBreaker = writeCircuitBreaker;
    }

    @Override
    public Optional<SeatLayoutResponse> find(Long scheduleId) {
        return execute(readCircuitBreaker, () -> Optional.ofNullable(cache().get(scheduleId, SeatLayoutResponse.class)));
    }

    @Override
    public void put(Long scheduleId, SeatLayoutResponse layout) {
        execute(writeCircuitBreaker, () -> {
            cache().put(scheduleId, layout);
            return null;
        });
    }

    @Override
    public void evict(Long scheduleId) {
        execute(writeCircuitBreaker, () -> {
            cache().evict(scheduleId);
            return null;
        });
    }

    private <T> T execute(CircuitBreaker circuitBreaker, Supplier<T> operation) {
        try {
            return circuitBreaker.executeSupplier(operation);
        } catch (RuntimeException exception) {
            throw new EventCacheAccessException(exception);
        }
    }

    private Cache cache() {
        Cache cache = cacheManager.getCache(SeatCacheNames.SEAT_LAYOUT);
        if (cache == null) {
            throw new IllegalStateException("캐시 설정을 찾을 수 없습니다: " + SeatCacheNames.SEAT_LAYOUT);
        }
        return cache;
    }
}
