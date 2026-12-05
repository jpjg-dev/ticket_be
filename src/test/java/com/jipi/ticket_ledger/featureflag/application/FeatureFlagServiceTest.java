package com.jipi.ticket_ledger.featureflag.application;

import com.jipi.ticket_ledger.featureflag.domain.QueueFeatureFlag;
import com.jipi.ticket_ledger.featureflag.domain.QueueFeatureFlagRepository;
import com.jipi.ticket_ledger.featureflag.domain.QueueMode;
import com.jipi.ticket_ledger.featureflag.domain.QueueModeSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FeatureFlagServiceTest {

    private static final Instant NOW = Instant.parse("2026-07-19T00:00:00Z");

    @Mock
    private QueueFeatureFlagRepository queueFeatureFlagRepository;

    private FeatureFlagService featureFlagService;

    @BeforeEach
    void setUp() {
        featureFlagService = new FeatureFlagService(queueFeatureFlagRepository, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("런타임 큐 모드는 DB 1행을 그대로 읽는다(OFF 면 OFF — Redis 장애로 ENFORCED 로 닫히지 않는다)")
    void runtimeModeReadsDurableValueOff() {
        when(queueFeatureFlagRepository.findById(QueueFeatureFlag.SINGLETON_ID))
                .thenReturn(Optional.of(new QueueFeatureFlag(QueueMode.OFF, NOW)));

        assertEquals(QueueMode.OFF, featureFlagService.getQueueModeForRuntime());
    }

    @Test
    @DisplayName("런타임 큐 모드는 DB 가 ENFORCED 면 ENFORCED")
    void runtimeModeReadsDurableValueEnforced() {
        when(queueFeatureFlagRepository.findById(QueueFeatureFlag.SINGLETON_ID))
                .thenReturn(Optional.of(new QueueFeatureFlag(QueueMode.ENFORCED, NOW)));

        assertEquals(QueueMode.ENFORCED, featureFlagService.getQueueModeForRuntime());
    }

    @Test
    @DisplayName("관리자 변경은 version 조건부 update 후 변경된 값을 돌려준다")
    void updateQueueModeUsesConditionalUpdate() {
        QueueFeatureFlag updatedFeatureFlag = new QueueFeatureFlag(QueueMode.ENFORCED, NOW);
        ReflectionTestUtils.setField(updatedFeatureFlag, "version", 1L);
        when(queueFeatureFlagRepository.updateModeIfVersionMatches(
                QueueFeatureFlag.SINGLETON_ID, QueueMode.ENFORCED, NOW, 0L)).thenReturn(1);
        when(queueFeatureFlagRepository.findById(QueueFeatureFlag.SINGLETON_ID))
                .thenReturn(Optional.of(updatedFeatureFlag));

        QueueModeSnapshot result = featureFlagService.updateQueueMode(QueueMode.ENFORCED, 0L);

        assertEquals(new QueueModeSnapshot(QueueMode.ENFORCED, 1L), result);
    }

    @Test
    @DisplayName("오래된 관리자 버전으로 변경하면 충돌 예외를 발생시킨다")
    void rejectsStaleAdminVersion() {
        when(queueFeatureFlagRepository.updateModeIfVersionMatches(
                QueueFeatureFlag.SINGLETON_ID, QueueMode.ENFORCED, NOW, 1L)).thenReturn(0);

        assertThrows(FeatureFlagVersionConflictException.class,
                () -> featureFlagService.updateQueueMode(QueueMode.ENFORCED, 1L));
        verify(queueFeatureFlagRepository, never()).findById(QueueFeatureFlag.SINGLETON_ID);
    }
}
