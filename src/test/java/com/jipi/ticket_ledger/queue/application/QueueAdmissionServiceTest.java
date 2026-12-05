package com.jipi.ticket_ledger.queue.application;

import com.jipi.ticket_ledger.featureflag.application.FeatureFlagService;
import com.jipi.ticket_ledger.featureflag.domain.QueueMode;
import com.jipi.ticket_ledger.queue.domain.QueueAdmissionSnapshot;
import com.jipi.ticket_ledger.queue.domain.QueueAdmissionClaimResult;
import com.jipi.ticket_ledger.queue.domain.QueueAdmissionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.lenient;
import static org.mockito.ArgumentMatchers.any;

@ExtendWith(MockitoExtension.class)
class QueueAdmissionServiceTest {

    @Mock
    private FeatureFlagService featureFlagService;

    @Mock
    private QueueAdmissionStore queueAdmissionStore;

    @Mock
    private QueueAdmissionMetrics metrics;

    @Mock
    private QueueAutoActivationManager autoActivationManager;

    @Mock
    private QueueLoadMonitor queueLoadMonitor;

    @InjectMocks
    private QueueAdmissionService queueAdmissionService;

    @BeforeEach
    void keepConfiguredModeWhenAutomaticActivationIsInactive() {
        lenient().when(autoActivationManager.resolve(any(QueueMode.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void offModeBypassesQueue() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.OFF);

        QueueAdmissionSnapshot result = queueAdmissionService.enter(1L, 10L);

        assertEquals(QueueAdmissionStatus.BYPASSED, result.status());
        verify(queueLoadMonitor).arrivalObserved();
        verify(queueAdmissionStore, never()).register(1L, 10L);
    }

    @Test
    void shadowModeObservesWithoutRegisteringUser() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.SHADOW);
        when(queueAdmissionStore.countWaiting(10L)).thenReturn(3L);

        QueueAdmissionSnapshot result = queueAdmissionService.enter(1L, 10L);

        assertEquals(QueueAdmissionStatus.BYPASSED, result.status());
        verify(metrics).record("SHADOW", "would_wait");
        verify(queueAdmissionStore, never()).register(1L, 10L);
    }

    @Test
    void automaticShadowModeIssuesPermitForInFlightTransition() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.SHADOW);
        when(autoActivationManager.isAutomaticControlEnabled()).thenReturn(true);
        when(queueAdmissionStore.issueBypassPermit(1L, 10L)).thenReturn("bypass-token");

        QueueAdmissionSnapshot result = queueAdmissionService.enter(1L, 10L);

        assertEquals(QueueAdmissionStatus.BYPASSED, result.status());
        assertEquals("bypass-token", result.queueToken());
    }

    @Test
    void enforcedModeRegistersAndReturnsPosition() {
        QueueAdmissionSnapshot waiting = QueueAdmissionSnapshot.waiting("token", 2L, 3L);
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.ENFORCED);
        when(queueAdmissionStore.register(1L, 10L)).thenReturn("token");
        when(queueAdmissionStore.getStatus(1L, 10L, "token")).thenReturn(waiting);

        QueueAdmissionSnapshot result = queueAdmissionService.enter(1L, 10L);

        assertEquals(waiting, result);
        verify(metrics).record("ENFORCED", "waiting");
    }

    @Test
    void enforcedModeRejectsReservationWithoutAdmittedToken() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.ENFORCED);
        when(queueAdmissionStore.claim(1L, 10L, "token"))
                .thenReturn(QueueAdmissionClaimResult.ADMISSION_UNAVAILABLE);

        assertThrows(
                QueueAdmissionRequiredException.class,
                () -> queueAdmissionService.claimForReservation(1L, 10L, "token")
        );
        verify(metrics).recordToken("admission_unavailable");
    }

    @Test
    void enforcedModeRejectsDuplicateClaim() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.ENFORCED);
        when(queueAdmissionStore.claim(1L, 10L, "token"))
                .thenReturn(QueueAdmissionClaimResult.ALREADY_CLAIMED);

        assertThrows(
                QueueAdmissionRequiredException.class,
                () -> queueAdmissionService.claimForReservation(1L, 10L, "token")
        );

        verify(metrics).recordToken("already_claimed");
    }

    @Test
    void offTransitionLetsExistingWaiterBypassQueue() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.OFF);

        QueueAdmissionSnapshot result = queueAdmissionService.getStatus(1L, 10L, "existing-token");

        assertEquals(QueueAdmissionStatus.BYPASSED, result.status());
        verify(queueAdmissionStore, never()).getStatus(1L, 10L, "existing-token");
    }

    @Test
    void offModeClaimSkipsQueueStoreSoRedisOutageDoesNotBlockReservation() {
        // #96: 모드는 DB 에서 읽으므로 Redis 장애와 무관하다. OFF 면 대기열 저장소(Redis)를 아예 부르지 않는다.
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.OFF);

        QueueAdmissionPermit permit = queueAdmissionService.claimForReservation(1L, 10L, null);

        assertEquals(false, permit.enforced());
        org.mockito.Mockito.verifyNoInteractions(queueAdmissionStore);
    }

    @Test
    void enforcedModeClaimConvertsRedisTimeoutToServiceUnavailable() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.ENFORCED);
        when(queueAdmissionStore.claim(1L, 10L, "token")).thenThrow(new QueryTimeoutException("redis timeout"));

        assertThrows(
                QueueTemporarilyUnavailableException.class,
                () -> queueAdmissionService.claimForReservation(1L, 10L, "token")
        );
    }

    @Test
    void enforcedModeConvertsRedisTimeoutToServiceUnavailable() {
        when(featureFlagService.getQueueModeForRuntime()).thenReturn(QueueMode.ENFORCED);
        when(queueAdmissionStore.register(1L, 10L)).thenThrow(new QueryTimeoutException("redis timeout"));

        assertThrows(
                QueueTemporarilyUnavailableException.class,
                () -> queueAdmissionService.enter(1L, 10L)
        );
    }

    @Test
    void cancelRemovesOwnedQueueEntry() {
        when(queueAdmissionStore.cancel(1L, 10L, "token")).thenReturn(true);

        queueAdmissionService.cancel(1L, 10L, "token");

        verify(queueAdmissionStore).cancel(1L, 10L, "token");
    }

    @Test
    void cancelRejectsUnknownOrClaimedQueueEntry() {
        when(queueAdmissionStore.cancel(1L, 10L, "token")).thenReturn(false);

        assertThrows(
                QueueAdmissionRequiredException.class,
                () -> queueAdmissionService.cancel(1L, 10L, "token")
        );
    }
}
