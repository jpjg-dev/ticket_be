package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReservationServiceTest {

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private SeatRepository seatRepository;

    @Mock
    private ReservationGroupRepository reservationGroupRepository;

    // 기본은 시스템 시계라 기존 시간 상대 검증이 그대로 유지된다.
    @Spy
    private Clock clock = Clock.systemDefaultZone();

    @Spy
    private ReservationCreationPolicy reservationCreationPolicy = new ReservationCreationPolicy();

    @InjectMocks
    private ReservationService reservationService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(reservationService, "holdDuration", Duration.ofMinutes(5));
        // 공연 시작 비교를 테스트의 LocalDateTime.now()와 같은 존으로 맞춰 CI 타임존에 무관하게 한다.
        ReflectionTestUtils.setField(reservationService, "serviceZoneId", ZoneId.systemDefault().getId());
    }

    @Test
    @DisplayName("createReservation: 정상적으로 예약 생성되고 좌석/예약 상태가 변경된다")
    void createReservationSuccess() {
        User user = createUser();
        Seat seat = createSeat();

        when(userRepository.getReferenceById(1L)).thenReturn(user);
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of(seat));
        when(reservationGroupRepository.save(any(ReservationGroup.class))).thenAnswer(invocation -> {
            ReservationGroup reservationGroup = invocation.getArgument(0);
            ReflectionTestUtils.setField(reservationGroup, "id", 77L);
            return reservationGroup;
        });
        Long reservationGroupId = reservationService.createReservation(1L, 1L, List.of(10L));

        assertEquals(77L, reservationGroupId);
        assertEquals(SeatStatus.HELD, seat.getStatus());

        ArgumentCaptor<Iterable<Reservation>> captor = ArgumentCaptor.forClass(Iterable.class);
        verify(reservationRepository).saveAll(captor.capture());

        Reservation savedReservation = captor.getValue().iterator().next();
        assertEquals(ReservationStatus.PENDING, savedReservation.getStatus());
        assertNotNull(savedReservation.getReservationGroup());
        assertEquals(ReservationGroupStatus.PENDING, savedReservation.getReservationGroup().getStatus());
        // 만료 시각은 그룹이 가진다(예약 행 사본은 V7 에서 삭제).
        assertEquals(savedReservation.getReservedAt().plus(Duration.ofMinutes(5)),
                savedReservation.getReservationGroup().getExpiresAt());
    }

    @Test
    @DisplayName("createReservation: 다중 좌석은 정렬된 id 순서로 일반 조회한다")
    void createReservationSortsSeatIdsBeforeQuery() {
        User user = createUser();
        Seat seat1 = createSeat();
        Seat seat2 = createSeat();

        when(userRepository.getReferenceById(1L)).thenReturn(user);
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L, 20L))).thenReturn(List.of(seat1, seat2));
        when(reservationGroupRepository.save(any(ReservationGroup.class))).thenAnswer(invocation -> {
            ReservationGroup reservationGroup = invocation.getArgument(0);
            ReflectionTestUtils.setField(reservationGroup, "id", 77L);
            return reservationGroup;
        });

        reservationService.createReservation(1L, 1L, List.of(20L, 10L));

        verify(seatRepository).findAllByIdInOrderByIdAsc(List.of(10L, 20L));
        verify(reservationRepository).saveAll(any());
    }

    @Test
    @DisplayName("createReservation: 사용자는 인증 필터가 확인했으므로 SELECT 하지 않고 참조(getReferenceById)만 쓴다")
    void createReservationUsesUserReferenceWithoutSelect() {
        User user = createUser();
        Seat seat = createSeat();
        when(userRepository.getReferenceById(1L)).thenReturn(user);
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of(seat));
        when(reservationGroupRepository.save(any(ReservationGroup.class))).thenAnswer(invocation -> invocation.getArgument(0));

        reservationService.createReservation(1L, 1L, List.of(10L));

        verify(userRepository).getReferenceById(1L);
        verify(userRepository, never()).findById(any());
    }

    @Test
    @DisplayName("createReservation: 좌석이 없으면 예외가 발생한다")
    void createReservationSeatNotFound() {
        when(userRepository.getReferenceById(1L)).thenReturn(createUser());
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of());

        assertThrows(EntityNotFoundException.class,
                () -> reservationService.createReservation(1L, 1L, List.of(10L)));

        verify(reservationRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("createReservation: AVAILABLE이 아닌 좌석은 예약할 수 없다")
    void createReservationSeatNotAvailable() {
        User user = createUser();
        Seat seat = createSeat();
        seat.hold();

        when(userRepository.getReferenceById(1L)).thenReturn(user);
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of(seat));
        when(reservationGroupRepository.save(any(ReservationGroup.class))).thenAnswer(invocation -> {
            ReservationGroup reservationGroup = invocation.getArgument(0);
            ReflectionTestUtils.setField(reservationGroup, "id", 77L);
            return reservationGroup;
        });

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> reservationService.createReservation(1L, 1L, List.of(10L)));

        assertEquals("선택 가능한 좌석만 예약 가능합니다.", exception.getMessage());
        verify(reservationRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("createReservation: 예매 오픈 전 공연의 좌석은 예약할 수 없다")
    void createReservationBeforeBookingOpen() {
        User user = createUser();
        Seat seat = createSeatWithBookingOpenAt(LocalDateTime.now().plusMinutes(10));

        when(userRepository.getReferenceById(1L)).thenReturn(user);
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of(seat));
        lenient().when(reservationGroupRepository.save(any(ReservationGroup.class))).thenAnswer(invocation -> {
            ReservationGroup reservationGroup = invocation.getArgument(0);
            ReflectionTestUtils.setField(reservationGroup, "id", 77L);
            return reservationGroup;
        });

        assertThrows(IllegalStateException.class,
                () -> reservationService.createReservation(1L, 1L, List.of(10L)));

        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        verify(reservationGroupRepository, never()).save(any());
        verify(reservationRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("createReservation: 이미 시작된(또는 종료된) 회차의 좌석은 예약할 수 없다")
    void createReservationScheduleAlreadyStarted() {
        User user = createUser();
        Seat seat = createSeatWithStartAt(LocalDateTime.now().minusMinutes(1));

        when(userRepository.getReferenceById(1L)).thenReturn(user);
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of(seat));
        lenient().when(reservationGroupRepository.save(any(ReservationGroup.class))).thenAnswer(invocation -> {
            ReservationGroup reservationGroup = invocation.getArgument(0);
            ReflectionTestUtils.setField(reservationGroup, "id", 77L);
            return reservationGroup;
        });

        assertThrows(IllegalStateException.class,
                () -> reservationService.createReservation(1L, 1L, List.of(10L)));

        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        verify(reservationGroupRepository, never()).save(any());
        verify(reservationRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("createReservation: 아직 시작되지 않은(예매 오픈된) 회차는 정상적으로 예약된다")
    void createReservationScheduleNotStartedSuccess() {
        User user = createUser();
        Seat seat = createSeatWithStartAt(LocalDateTime.now().plusHours(1));

        when(userRepository.getReferenceById(1L)).thenReturn(user);
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of(seat));
        when(reservationGroupRepository.save(any(ReservationGroup.class))).thenAnswer(invocation -> {
            ReservationGroup reservationGroup = invocation.getArgument(0);
            ReflectionTestUtils.setField(reservationGroup, "id", 77L);
            return reservationGroup;
        });

        Long reservationGroupId = reservationService.createReservation(1L, 1L, List.of(10L));

        assertEquals(77L, reservationGroupId);
        assertEquals(SeatStatus.HELD, seat.getStatus());
        verify(reservationRepository).saveAll(any());
    }

    @Test
    @DisplayName("createReservation: 회차 A 로 입장해 회차 B 좌석을 요청하면 거절하고 아무것도 저장하지 않는다")
    void createReservationRejectsSeatOfOtherSchedule() {
        Seat otherScheduleSeat = createSeatInSchedule(2L);
        when(userRepository.getReferenceById(1L)).thenReturn(createUser());
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L))).thenReturn(List.of(otherScheduleSeat));

        assertScheduleMismatchRejected(List.of(10L), otherScheduleSeat);
    }

    @Test
    @DisplayName("createReservation: 회차 A 좌석에 회차 B 좌석을 섞어 요청해도 거절하고 아무것도 저장하지 않는다")
    void createReservationRejectsMixedScheduleSeats() {
        Seat ownSeat = createSeatInSchedule(1L);
        Seat otherScheduleSeat = createSeatInSchedule(2L);
        when(userRepository.getReferenceById(1L)).thenReturn(createUser());
        when(seatRepository.findAllByIdInOrderByIdAsc(List.of(10L, 20L))).thenReturn(List.of(ownSeat, otherScheduleSeat));

        assertScheduleMismatchRejected(List.of(10L, 20L), ownSeat, otherScheduleSeat);
    }

    private void assertScheduleMismatchRejected(List<Long> seatIds, Seat... seats) {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> reservationService.createReservation(1L, 1L, seatIds));

        assertEquals("선택한 회차와 좌석 정보가 일치하지 않습니다.", exception.getMessage());
        for (Seat seat : seats) {
            assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        }
        verify(reservationGroupRepository, never()).save(any());
        verify(reservationRepository, never()).saveAll(any());
    }

    private Seat createSeatInSchedule(Long scheduleId) {
        Seat seat = createSeat();
        ReflectionTestUtils.setField(seat.getSchedule(), "id", scheduleId);
        return seat;
    }

    private Seat createSeat() {
        return createSeatWithBookingOpenAt(LocalDateTime.now());
    }

    private Seat createSeatWithBookingOpenAt(LocalDateTime bookingOpenAt) {
        Event event = new Event("공연", "설명", "장소", bookingOpenAt, LocalDateTime.now());
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1), LocalDateTime.now().plusDays(1).plusHours(2), LocalDateTime.now());
        ReflectionTestUtils.setField(schedule, "id", 1L);
        return new Seat(schedule, "A-1", "VIP", 100000, LocalDateTime.now());
    }

    private Seat createSeatWithStartAt(LocalDateTime startAt) {
        Event event = new Event("공연", "설명", "장소", LocalDateTime.now().minusDays(1), LocalDateTime.now());
        Schedule schedule = new Schedule(event, startAt, startAt.plusHours(2), LocalDateTime.now());
        ReflectionTestUtils.setField(schedule, "id", 1L);
        return new Seat(schedule, "A-1", "VIP", 100000, LocalDateTime.now());
    }

    private User createUser() {
        return new User("user@test.com", "password", "테스터", LocalDateTime.now());
    }
}
