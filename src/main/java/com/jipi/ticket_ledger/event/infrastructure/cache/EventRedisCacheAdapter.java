package com.jipi.ticket_ledger.event.infrastructure.cache;

import com.jipi.ticket_ledger.event.application.cache.EventCache;
import com.jipi.ticket_ledger.event.application.cache.EventCacheAccessException;
import com.jipi.ticket_ledger.event.application.model.EventDetailResponse;
import com.jipi.ticket_ledger.event.application.model.EventListCacheResponse;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.Supplier;

@Component
public class EventRedisCacheAdapter implements EventCache {

    private static final String EVENT_LIST_KEY = "all";

    private final CacheManager cacheManager;
    private final CircuitBreaker eventRedisCacheReadCircuitBreaker;
    private final CircuitBreaker eventRedisCacheWriteCircuitBreaker;

    public EventRedisCacheAdapter(
            CacheManager cacheManager,
            @Qualifier("eventRedisCacheReadCircuitBreaker") CircuitBreaker eventRedisCacheReadCircuitBreaker,
            @Qualifier("eventRedisCacheWriteCircuitBreaker") CircuitBreaker eventRedisCacheWriteCircuitBreaker
    ) {
        this.cacheManager = cacheManager;
        this.eventRedisCacheReadCircuitBreaker = eventRedisCacheReadCircuitBreaker;
        this.eventRedisCacheWriteCircuitBreaker = eventRedisCacheWriteCircuitBreaker;
    }

    @Override
    public Optional<EventListCacheResponse> findEventList() {
        return get(EventCacheNames.EVENT_LIST, EVENT_LIST_KEY, EventListCacheResponse.class);
    }

    @Override
    public Optional<EventDetailResponse> findEventDetail(Long eventId) {
        return get(EventCacheNames.EVENT_DETAIL, eventId, EventDetailResponse.class);
    }

    @Override
    public void putEventList(EventListCacheResponse response) {
        put(EventCacheNames.EVENT_LIST, EVENT_LIST_KEY, response);
    }

    @Override
    public void putEventDetail(Long eventId, EventDetailResponse response) {
        put(EventCacheNames.EVENT_DETAIL, eventId, response);
    }

    private <T> Optional<T> get(String cacheName, Object key, Class<T> type) {
        return executeRead(() -> Optional.ofNullable(cache(cacheName).get(key, type)));
    }

    private void put(String cacheName, Object key, Object value) {
        executeWrite(() -> {
            cache(cacheName).put(key, value);
            return null;
        });
    }

    private <T> T executeRead(Supplier<T> operation) {
        return execute(eventRedisCacheReadCircuitBreaker, operation);
    }

    private <T> T executeWrite(Supplier<T> operation) {
        return execute(eventRedisCacheWriteCircuitBreaker, operation);
    }

    private <T> T execute(CircuitBreaker circuitBreaker, Supplier<T> operation) {
        try {
            return circuitBreaker.executeSupplier(operation);
        } catch (CallNotPermittedException exception) {
            throw new EventCacheAccessException(exception);
        } catch (RuntimeException exception) {
            throw new EventCacheAccessException(exception);
        }
    }

    private Cache cache(String cacheName) {
        Cache cache = cacheManager.getCache(cacheName);
        if (cache == null) {
            throw new IllegalStateException("캐시 설정을 찾을 수 없습니다: " + cacheName);
        }
        return cache;
    }
}
