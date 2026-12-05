package com.jipi.ticket_ledger.event.application.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("cache.event.policy")
public record EventCachePolicyProperties(
        // 회차 시작 직전에 캐시가 만료되도록 TTL 을 줄이는 여유(지난 회차 노출 방지).
        Duration scheduleBoundarySafetyMargin
) {
}
