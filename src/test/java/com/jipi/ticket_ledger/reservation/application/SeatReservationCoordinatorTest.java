package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.reservation.application.lock.SeatLockBusyException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockHandle;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockInfrastructureException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.sql.SQLException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeatReservationCoordinatorTest {

    @Mock
    private SeatLockManager seatLockManager;

    @Mock
    private ReservationService reservationService;

    @Mock
    private SeatLockHandle lockHandle;

    @Test
    void releasesRedisLockAfterTransactionalServiceReturns() {
        SeatReservationCoordinator coordinator = coordinator();
        when(seatLockManager.acquire(List.of(20L, 10L))).thenReturn(lockHandle);
        when(reservationService.createReservation(1L, 5L, List.of(20L, 10L))).thenReturn(77L);

        Long result = coordinator.createReservation(1L, 5L, List.of(20L, 10L));

        assertEquals(77L, result);
        InOrder order = inOrder(reservationService, lockHandle);
        order.verify(reservationService).createReservation(1L, 5L, List.of(20L, 10L));
        order.verify(lockHandle).close();
    }

    @Test
    void convertsOptimisticConflictToImmediateSeatConflictWithoutRetry() {
        SeatReservationCoordinator coordinator = coordinator();
        when(seatLockManager.acquire(List.of(10L))).thenReturn(lockHandle);
        when(reservationService.createReservation(1L, 5L, List.of(10L)))
                .thenThrow(new ObjectOptimisticLockingFailureException("Seat", 10L));

        assertThrows(
                SeatLockBusyException.class,
                () -> coordinator.createReservation(1L, 5L, List.of(10L))
        );

        verify(reservationService).createReservation(1L, 5L, List.of(10L));
        verify(lockHandle).close();
    }

    @Test
    void convertsActiveSeatUniqueViolationToImmediateSeatConflict() {
        SeatReservationCoordinator coordinator = coordinator();
        when(seatLockManager.acquire(List.of(10L))).thenReturn(lockHandle);
        when(reservationService.createReservation(1L, 5L, List.of(10L)))
                .thenThrow(integrityViolation(SeatReservationCoordinator.ACTIVE_SEAT_CONSTRAINT));

        assertThrows(SeatLockBusyException.class, () -> coordinator.createReservation(1L, 5L, List.of(10L)));

        verify(lockHandle).close();
    }

    @Test
    void rethrowsOtherIntegrityViolations() {
        SeatReservationCoordinator coordinator = coordinator();
        when(seatLockManager.acquire(List.of(10L))).thenReturn(lockHandle);
        DataIntegrityViolationException other = integrityViolation("fk57amums6j9fkqwbpw4oceyw9i");
        when(reservationService.createReservation(1L, 5L, List.of(10L))).thenThrow(other);

        DataIntegrityViolationException thrown = assertThrows(DataIntegrityViolationException.class,
                () -> coordinator.createReservation(1L, 5L, List.of(10L)));

        assertEquals(other, thrown);
        verify(lockHandle).close();
    }

    private static DataIntegrityViolationException integrityViolation(String constraintName) {
        return new DataIntegrityViolationException("could not execute statement",
                new ConstraintViolationException("duplicate key", new SQLException("duplicate key", "23505"), constraintName));
    }

    @Test
    void propagatesSeatLockInfrastructureFailureWithoutDatabaseFallback() {
        // Redis 장애·회로 OPEN·Redisson 단독 부분 장애 모두 같은 예외로 올라온다. DB 로 우회하지 않는다(#95).
        SeatReservationCoordinator coordinator = coordinator();
        SeatLockInfrastructureException failure =
                new SeatLockInfrastructureException(new RuntimeException("redis down"));
        when(seatLockManager.acquire(List.of(10L, 20L))).thenThrow(failure);

        SeatLockInfrastructureException result = assertThrows(
                SeatLockInfrastructureException.class,
                () -> coordinator.createReservation(1L, 5L, List.of(10L, 20L))
        );

        assertSame(failure, result);
        verifyNoInteractions(reservationService);
    }

    private SeatReservationCoordinator coordinator() {
        return new SeatReservationCoordinator(seatLockManager, reservationService);
    }
}
