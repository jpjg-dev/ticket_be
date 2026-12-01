package com.jipi.ticket_ledger.user.application;

import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import com.jipi.ticket_ledger.user.application.model.ResponseMeDTO;
import com.jipi.ticket_ledger.user.application.model.ResponseMyPageDTO;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserApplicationServiceTest {

    private static final List<com.jipi.ticket_ledger.payment.domain.PaymentStatus> MYPAGE_PAYMENT_STATUSES = List.of(
            com.jipi.ticket_ledger.payment.domain.PaymentStatus.APPROVED,
            com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCELING,
            com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCEL_REVIEW,
            com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCELED
    );

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @InjectMocks
    private UserQueryService userQueryService;

    @Spy
    private MyPageResponseMapper responseMapper = new MyPageResponseMapper();

    @InjectMocks
    private MyPageQueryService myPageQueryService;

    @Test
    @DisplayName("getMyInfo: 로그인 사용자 기본 정보를 반환한다")
    void getMyInfoSuccess() {
        User user = createUser(1L, "user@test.com", "테스터");
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));

        ResponseMeDTO response = userQueryService.getMyInfo(1L);

        assertEquals(1L, response.id());
        assertEquals("user@test.com", response.email());
        assertEquals("테스터", response.name());
        assertEquals("ROLE_USER", response.role());
        assertEquals("ACTIVE", response.status());
    }

    @Test
    @DisplayName("getMyInfo: 사용자를 찾을 수 없으면 예외가 발생한다")
    void getMyInfoUserNotFound() {
        when(userRepository.findById(404L)).thenReturn(Optional.empty());

        assertThrows(EntityNotFoundException.class, () -> userQueryService.getMyInfo(404L));
    }

    @Test
    @DisplayName("getUserInfo: 본인 마이페이지의 예약/결제 내역을 group 기준으로 반환한다")
    void getUserInfoSuccess() {
        User user = createUser(1L, "user@test.com", "테스터");
        ReservationFixture approvedFixture = createConfirmedReservationFixture(user, 10L, 100L, "A-1", "A-2");
        ReservationFixture canceledFixture = createCanceledReservationFixture(user, 20L, 200L, "B-1");

        when(userRepository.existsById(1L)).thenReturn(true);
        when(reservationRepository.findByReservationGroupUserIdAndReservationGroupStatusIn(
                eq(1L),
                eq(List.of(ReservationGroupStatus.CONFIRMED, ReservationGroupStatus.CANCELED)),
                eq(Sort.by(Sort.Direction.DESC, "id"))
        )).thenReturn(List.of(
                approvedFixture.reservations().get(0),
                approvedFixture.reservations().get(1),
                canceledFixture.reservations().get(0)
        ));
        when(paymentRepository.findByReservationGroupUserIdAndStatusIn(
                eq(1L),
                eq(MYPAGE_PAYMENT_STATUSES),
                eq(Sort.by(Sort.Direction.DESC, "requestedAt"))
        )).thenReturn(List.of(approvedFixture.payment(), canceledFixture.payment()));

        ResponseMyPageDTO response = myPageQueryService.getUserInfo(1L, 1L);

        assertEquals(2, response.reservations().size());
        assertEquals(10L, response.reservations().get(0).reservationGroupId());
        assertEquals("CONFIRMED", response.reservations().get(0).status());
        assertEquals("테스트 공연", response.reservations().get(0).eventTitle());
        assertEquals(2, response.reservations().get(0).seats().size());
        assertEquals("A-1", response.reservations().get(0).seats().get(0).seatNumber());
        assertEquals(20L, response.reservations().get(1).reservationGroupId());
        assertEquals("CANCELED", response.reservations().get(1).status());

        assertEquals(2, response.payments().size());
        assertEquals(100L, response.payments().get(0).paymentId());
        assertEquals(10L, response.payments().get(0).reservationGroupId());
        assertEquals("APPROVED", response.payments().get(0).status());
        assertEquals(200000, response.payments().get(0).amount());
        assertEquals(2, response.payments().get(0).seats().size());
        assertEquals(200L, response.payments().get(1).paymentId());
        assertEquals("CANCELED", response.payments().get(1).status());

        verify(reservationRepository, never()).findByReservationGroupIdWithSeat(10L);
        verify(reservationRepository, never()).findByReservationGroupIdWithSeat(20L);
    }

    @Test
    @DisplayName("getUserInfo: 취소 진행 중(CANCELING) 결제도 마이페이지에 노출된다")
    void getUserInfoExposesCancelingPayment() {
        User user = createUser(1L, "user@test.com", "테스터");
        ReservationFixture cancelingFixture = createCancelingReservationFixture(user, 30L, 300L, "C-1");

        when(userRepository.existsById(1L)).thenReturn(true);
        when(reservationRepository.findByReservationGroupUserIdAndReservationGroupStatusIn(
                eq(1L),
                eq(List.of(ReservationGroupStatus.CONFIRMED, ReservationGroupStatus.CANCELED)),
                eq(Sort.by(Sort.Direction.DESC, "id"))
        )).thenReturn(List.of(cancelingFixture.reservations().get(0)));
        when(paymentRepository.findByReservationGroupUserIdAndStatusIn(
                eq(1L),
                eq(MYPAGE_PAYMENT_STATUSES),
                eq(Sort.by(Sort.Direction.DESC, "requestedAt"))
        )).thenReturn(List.of(cancelingFixture.payment()));

        ResponseMyPageDTO response = myPageQueryService.getUserInfo(1L, 1L);

        assertEquals(1, response.payments().size());
        assertEquals("CANCELING", response.payments().get(0).status());
        assertEquals(300L, response.payments().get(0).paymentId());
    }

    @Test
    @DisplayName("getUserInfo: 취소 확인 중(CANCEL_REVIEW) 결제도 마이페이지에서 사라지지 않는다")
    void getUserInfoExposesCancelReviewPayment() {
        User user = createUser(1L, "user@test.com", "테스터");
        ReservationFixture reviewFixture = createCancelingReservationFixture(user, 40L, 400L, "D-1");
        reviewFixture.payment().holdForCancelReview(com.jipi.ticket_ledger.payment.domain.PaymentReviewReason.PG_RESPONSE_MISMATCH);

        when(userRepository.existsById(1L)).thenReturn(true);
        when(reservationRepository.findByReservationGroupUserIdAndReservationGroupStatusIn(
                eq(1L),
                eq(List.of(ReservationGroupStatus.CONFIRMED, ReservationGroupStatus.CANCELED)),
                eq(Sort.by(Sort.Direction.DESC, "id"))
        )).thenReturn(List.of(reviewFixture.reservations().get(0)));
        when(paymentRepository.findByReservationGroupUserIdAndStatusIn(
                eq(1L),
                eq(MYPAGE_PAYMENT_STATUSES),
                eq(Sort.by(Sort.Direction.DESC, "requestedAt"))
        )).thenReturn(List.of(reviewFixture.payment()));

        ResponseMyPageDTO response = myPageQueryService.getUserInfo(1L, 1L);

        assertEquals(1, response.payments().size());
        assertEquals("CANCEL_REVIEW", response.payments().get(0).status());
        assertEquals(400L, response.payments().get(0).paymentId());
    }

    @Test
    @DisplayName("getUserInfo: 존재하지 않는 userId면 예외가 발생한다")
    void getUserInfoUserNotFound() {
        when(userRepository.existsById(404L)).thenReturn(false);

        assertThrows(EntityNotFoundException.class, () -> myPageQueryService.getUserInfo(404L, 404L));
        verify(reservationRepository, never()).findByReservationGroupUserIdAndReservationGroupStatusIn(
                eq(404L),
                eq(List.of(ReservationGroupStatus.CONFIRMED, ReservationGroupStatus.CANCELED)),
                eq(Sort.by(Sort.Direction.DESC, "id"))
        );
    }

    @Test
    @DisplayName("getUserInfo: 다른 사용자의 마이페이지는 존재 여부와 무관하게 403(ForbiddenAccessException) — id 열거 차단")
    void getUserInfoForbiddenOtherUser() {
        assertThrows(ForbiddenAccessException.class, () -> myPageQueryService.getUserInfo(2L, 1L));
        // 없는 사용자 id 여도 404 가 아니라 같은 403 이다(존재 확인보다 소유자 비교가 먼저).
        assertThrows(ForbiddenAccessException.class, () -> myPageQueryService.getUserInfo(404L, 1L));
        verify(userRepository, never()).existsById(any());
        verify(paymentRepository, never()).findByReservationGroupUserIdAndStatusIn(
                eq(2L),
                eq(MYPAGE_PAYMENT_STATUSES),
                eq(Sort.by(Sort.Direction.DESC, "requestedAt"))
        );
    }

    private ReservationFixture createConfirmedReservationFixture(User user, Long reservationGroupId, Long paymentId, String... seatNumbers) {
        LocalDateTime now = LocalDateTime.now();
        Instant occurredAt = Instant.now();
        ReservationGroup reservationGroup = createReservationGroup(user, reservationGroupId, occurredAt);
        List<Reservation> reservations = createReservations(user, reservationGroup, now, occurredAt, seatNumbers);
        Payment payment = new Payment(reservationGroup, 200000, occurredAt, "order-" + paymentId, "KRW");
        ReflectionTestUtils.setField(payment, "id", paymentId);
        payment.confirming(java.time.Instant.now());
        payment.approve("payment-key-" + paymentId, "CARD", "DONE", java.time.Instant.now());
        reservations.forEach(reservation -> {
            reservation.confirm();
            reservation.getSeat().book();
        });
        reservationGroup.confirm();
        return new ReservationFixture(reservations, payment);
    }

    private ReservationFixture createCanceledReservationFixture(User user, Long reservationGroupId, Long paymentId, String... seatNumbers) {
        ReservationFixture fixture = createConfirmedReservationFixture(user, reservationGroupId, paymentId, seatNumbers);
        fixture.payment().startCanceling(java.time.Instant.now());
        fixture.payment().cancel(Instant.now());
        fixture.reservations().forEach(reservation -> {
            reservation.cancel(java.time.Instant.now());
            reservation.getSeat().releaseBooked();
        });
        fixture.reservations().get(0).getReservationGroup().cancel();
        return fixture;
    }

    private ReservationFixture createCancelingReservationFixture(User user, Long reservationGroupId, Long paymentId, String... seatNumbers) {
        ReservationFixture fixture = createConfirmedReservationFixture(user, reservationGroupId, paymentId, seatNumbers);
        // startCanceling 은 payment 행만 CANCELING 으로 바꾸고 group/reservation/seat 는 그대로 둔다.
        fixture.payment().startCanceling(java.time.Instant.now());
        return fixture;
    }

    private List<Reservation> createReservations(
            User user,
            ReservationGroup reservationGroup,
            LocalDateTime now,
            Instant occurredAt,
            String... seatNumbers
    ) {
        Event event = new Event("테스트 공연", "설명", "테스트홀", now.minusDays(1), now);
        Schedule schedule = new Schedule(event, now.plusDays(1), now.plusDays(1).plusHours(2), now);

        return java.util.stream.IntStream.range(0, seatNumbers.length)
                .mapToObj(index -> {
                    Seat seat = new Seat(schedule, seatNumbers[index], "VIP", 100000, now);
                    seat.hold();
                    Reservation reservation = new Reservation(user, seat, reservationGroup, occurredAt, reservationGroup.getExpiresAt());
                    ReflectionTestUtils.setField(reservation, "id", reservationGroup.getId() * 10 + index);
                    return reservation;
                })
                .toList();
    }

    private ReservationGroup createReservationGroup(User user, Long reservationGroupId, Instant now) {
        ReservationGroup reservationGroup = new ReservationGroup(user, now, now.plusSeconds(300));
        ReflectionTestUtils.setField(reservationGroup, "id", reservationGroupId);
        return reservationGroup;
    }

    private User createUser(Long userId, String email, String name) {
        User user = new User(email, "encoded-password", name, LocalDateTime.now());
        ReflectionTestUtils.setField(user, "id", userId);
        return user;
    }

    private record ReservationFixture(List<Reservation> reservations, Payment payment) {
    }
}
