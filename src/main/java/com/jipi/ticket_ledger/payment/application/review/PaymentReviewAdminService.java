package com.jipi.ticket_ledger.payment.application.review;

import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.payment.application.event.PaymentEvent;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentManualResolutionAuditStore;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * 수동 확인(REVIEW) 결제의 관리자 조회·종결 유스케이스.
 * PG 는 호출하지 않는다 — 환불이 필요하면 관리자가 토스 콘솔에서 먼저 처리한 뒤 종결한다.
 * 종결은 한 트랜잭션: 결제 비관적 락 → 상태 재확인 → 도메인 전이 → 예약/좌석 전이 → (취소) Outbox → 감사 기록.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentReviewAdminService {

    // API 계약상 목록 상한. 대상이 드물어 페이지네이션은 두지 않는다(환경별로 달라지는 값이 아니라 코드 상수).
    static final int MAX_REVIEW_ITEMS = 100;
    private static final int MAX_REASON_LENGTH = 200;

    private final PaymentRepository paymentRepository;
    private final ReservationRepository reservationRepository;
    private final PaymentEventOutbox paymentEventOutbox;
    private final PaymentManualResolutionAuditStore auditStore;
    private final Clock clock;

    @Transactional(readOnly = true)
    public List<PaymentReviewItem> findReviews() {
        // 진입 시각 순 정렬·상한은 DB 한 쿼리가 맡는다(두 진입 시각 컬럼이 모두 timestamptz).
        return paymentRepository.findReviewsOrderByGrayZoneEnteredAt(PageRequest.of(0, MAX_REVIEW_ITEMS)).stream()
                .map(PaymentReviewAdminService::toItem)
                .toList();
    }

    @Transactional
    public PaymentManualResolution resolve(Long paymentId, Long adminUserId, String reason) {
        if (adminUserId == null) {
            throw new ForbiddenAccessException("관리자 식별자가 필요합니다.");
        }
        if (reason == null || reason.isBlank() || reason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("종결 사유는 1자 이상 200자 이하여야 합니다.");
        }

        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));
        PaymentStatus fromStatus = payment.getStatus();
        Instant resolvedAt = clock.instant();

        switch (fromStatus) {
            case CONFIRM_REVIEW -> failConfirmReview(payment);
            case CANCEL_REVIEW -> cancelCancelReview(payment, resolvedAt);
            default -> throw new IllegalStateException("수동 확인 상태의 결제만 종결할 수 있습니다. status=" + fromStatus);
        }

        PaymentManualResolution resolution = new PaymentManualResolution(
                payment.getId(), fromStatus, payment.getStatus(), payment.getReviewReason(),
                adminUserId, reason, resolvedAt);
        auditStore.record(resolution);
        log.warn("Gray-zone payment resolved by admin. paymentId={} orderId={} fromStatus={} toStatus={} reviewReason={} adminUserId={}",
                payment.getId(), payment.getOrderId(), fromStatus, payment.getStatus(), payment.getReviewReason(), adminUserId);
        return resolution;
    }

    // 승인 확인 종결: 자동 FAIL 경로와 같은 목표 상태(FAILED / EXPIRED / HELD→AVAILABLE). 이벤트 없음.
    private void failConfirmReview(Payment payment) {
        List<Reservation> reservations = loadReservations(payment);
        payment.failFromReview();
        payment.getReservationGroup().expireReservations(reservations);
    }

    // 취소 확인 종결: 취소 FINALIZE 와 같은 목표 상태(CANCELED / CANCELED / BOOKED→AVAILABLE) + 취소 이벤트.
    private void cancelCancelReview(Payment payment, Instant canceledAt) {
        List<Reservation> reservations = loadReservations(payment);
        payment.cancelFromReview(canceledAt);
        payment.getReservationGroup().cancel();
        reservations.forEach(reservation -> {
            reservation.cancel(canceledAt);
            reservation.getSeat().releaseBooked();
        });
        paymentEventOutbox.append(PaymentEvent.canceled(payment, PaymentEventSource.MANUAL));
    }

    private List<Reservation> loadReservations(Payment payment) {
        return reservationRepository.findByReservationGroupIdWithSeat(payment.getReservationGroup().getId());
    }

    private static PaymentReviewItem toItem(Payment payment) {
        Instant enteredAt = payment.getStatus() == PaymentStatus.CONFIRM_REVIEW
                ? payment.getConfirmingAt()
                : payment.getCancelingAt();
        return new PaymentReviewItem(
                payment.getId(),
                payment.getOrderId(),
                payment.getStatus(),
                payment.getReviewReason(),
                enteredAt,
                payment.totalAmountWithVat()
        );
    }
}
