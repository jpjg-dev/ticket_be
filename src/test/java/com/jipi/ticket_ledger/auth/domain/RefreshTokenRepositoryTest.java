package com.jipi.ticket_ledger.auth.domain;

import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

// refresh 토큰 소비(회전) 쿼리의 조건을 하나씩만 어긋나게 해 각각 단독으로 거부되는지 본다(#93 S5).
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class RefreshTokenRepositoryTest extends PostgresTestContainerSupport {

    private static final Instant NOW = Instant.parse("2026-12-06T00:00:00Z");
    private static final Instant EXPIRES_AT = NOW.plusSeconds(60);
    private static final String JTI = "jti-1";
    private static final String HASH = "hash-1";

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private EntityManager entityManager;

    private Long userId;
    private Long otherUserId;

    @BeforeEach
    void setUp() {
        User user = new User("refresh-owner@test.com", "encoded-password", "owner", NOW.minusSeconds(600));
        User other = new User("refresh-other@test.com", "encoded-password", "other", NOW.minusSeconds(600));
        entityManager.persist(user);
        entityManager.persist(other);
        entityManager.persist(new RefreshToken(user, HASH, JTI, EXPIRES_AT, NOW.minusSeconds(600)));
        entityManager.flush();
        userId = user.getId();
        otherUserId = other.getId();
    }

    @Test
    @DisplayName("대조군: 조건이 모두 맞으면 한 번만 소비하고, 같은 토큰 재사용(로그아웃·회전 후)은 0건")
    void consumesOnceThenRejectsReuse() {
        assertEquals(1, refreshTokenRepository.consumeIfActive(JTI, userId, HASH, NOW));
        assertEquals(0, refreshTokenRepository.consumeIfActive(JTI, userId, HASH, NOW));
    }

    @Test
    @DisplayName("해시가 다르면(탈취한 jti 로 위조 토큰) 소비하지 않는다")
    void rejectsHashMismatch() {
        assertEquals(0, refreshTokenRepository.consumeIfActive(JTI, userId, "other-hash", NOW));
        assertEquals(1, refreshTokenRepository.consumeIfActive(JTI, userId, HASH, NOW));
    }

    @Test
    @DisplayName("다른 사용자 id 로는 소비하지 않는다")
    void rejectsOtherOwner() {
        assertEquals(0, refreshTokenRepository.consumeIfActive(JTI, otherUserId, HASH, NOW));
        assertEquals(1, refreshTokenRepository.consumeIfActive(JTI, userId, HASH, NOW));
    }

    @Test
    @DisplayName("만료 시각 정각부터는 소비하지 않는다(expiresAt > now, 1초 전은 소비)")
    void rejectsExpiredAtBoundary() {
        assertEquals(0, refreshTokenRepository.consumeIfActive(JTI, userId, HASH, EXPIRES_AT));
        assertEquals(0, refreshTokenRepository.consumeIfActive(JTI, userId, HASH, EXPIRES_AT.plusSeconds(1)));
        assertEquals(1, refreshTokenRepository.consumeIfActive(JTI, userId, HASH, EXPIRES_AT.minusSeconds(1)));
    }
}
