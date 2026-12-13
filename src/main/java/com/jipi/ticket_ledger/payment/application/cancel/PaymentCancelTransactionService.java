package com.jipi.ticket_ledger.payment.application.cancel;

import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.application.event.PaymentEvent;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.global.log.PaymentLogFormatter;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 취소의 DB 트랜잭션 경계만 담당한다. 외부 PG 호출은 이 계층에 두지 않는다.
 * (1) markCanceling: 소유자 검증 + APPROVED -> CANCELING durable 마커 커밋,
 * (2) applyDecision: 행 락을 다시 잡고 CANCELING 을 재확인한 뒤 결정을 적용하는 두 트랜잭션으로 분리한다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentCancelTransactionService {

    private final PaymentRepository paymentRepository;
    private final ReservationRepository reservationRepository;
    private final PaymentEventOutbox paymentEventOutbox;
    private final RefundDeadlinePolicy refundDeadlinePolicy;
    private final Clock clock;

    /**
     * (1) write 트랜잭션에서 행 락을 잡고 소유자 검증 후 APPROVED -> CANCELING durable 마커를 남긴다.
     * <ul>
     *   <li>소유자 불일치 → throw(무쓰기, {@link ForbiddenAccessException} → 403)</li>
     *   <li>CANCELED → 멱등 종료 신호 스냅샷 반환(외부 호출 불필요)</li>
     *   <li>paymentKey blank → throw</li>
     *   <li>APPROVED + 환불 마감 뒤 → throw(무쓰기, {@link RefundDeadlinePolicy})</li>
     *   <li>APPROVED → startCanceling 후 스냅샷 반환</li>
     *   <li>CANCELING(재진입) → 마킹 없이 스냅샷 반환</li>
     *   <li>그 외(READY/FAILED 등) → throw</li>
     * </ul>
     * 이 메서드가 스냅샷(비 멱등)을 반환하면 결제는 최소 CANCELING durable 상태가 보장된다.
     */
    @Transactional
    public CancelingPaymentSnapshot markCanceling(Long paymentId, Long requesterUserId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));

        Long reservationGroupId = payment.getReservationGroup().getId();
        Long ownerUserId = payment.getReservationGroup().getUser().getId();

        verifyOwner(payment, requesterUserId, reservationGroupId, ownerUserId);

        log.info("event={} orderId={} paymentId={} reservationGroupId={} reason={} paymentKeyMasked={}",
                LogEvents.PAYMENT_CANCEL_START, payment.getOrderId(), payment.getId(), reservationGroupId,
                "REQUEST", PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));

        if (payment.getStatus() == PaymentStatus.CANCELED) {
            log.info("event={} orderId={} paymentId={} reservationGroupId={} reason={} pgStatus={} paymentKeyMasked={}",
                    LogEvents.PAYMENT_CANCEL_SUCCESS, payment.getOrderId(), payment.getId(), reservationGroupId,
                    "ALREADY_CANCELED", payment.getPgStatus(), PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));
            return CancelingPaymentSnapshot.alreadyCanceled(payment.getId(), payment.getOrderId(), reservationGroupId);
        }

        if (payment.getPaymentKey() == null || payment.getPaymentKey().isBlank()) {
            log.warn("event={} orderId={} paymentId={} reservationGroupId={} reason={} paymentKeyMasked={}",
                    LogEvents.PAYMENT_CANCEL_REJECT, payment.getOrderId(), payment.getId(), reservationGroupId,
                    "MISSING_PAYMENT_KEY", PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));
            throw new IllegalStateException("PG 결제키가 없어 취소할 수 없습니다.");
        }

        if (payment.getStatus() == PaymentStatus.APPROVED) {
            Instant now = clock.instant();
            rejectAfterRefundDeadline(payment, reservationGroupId, now);
            payment.startCanceling(now);
            return toSnapshot(payment, reservationGroupId, ownerUserId);
        }

        if (payment.getStatus() == PaymentStatus.CANCELING) {
            // 재진입: 이미 durable 마커가 있으므로 추가 마킹 없이 스냅샷만 반환한다.
            return toSnapshot(payment, reservationGroupId, ownerUserId);
        }

        log.warn("event={} orderId={} paymentId={} reservationGroupId={} reason={} paymentKeyMasked={}",
                LogEvents.PAYMENT_CANCEL_REJECT, payment.getOrderId(), payment.getId(), reservationGroupId,
                "INVALID_PAYMENT_STATUS", PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));
        throw new IllegalStateException("승인된 결제만 취소할 수 있습니다.");
    }

    private void rejectAfterRefundDeadline(Payment payment, Long reservationGroupId, Instant now) {
        // 한 예매 그룹의 좌석은 모두 같은 회차다(ReservationCreationPolicy).
        LocalDateTime showStartAt = ReservationRepository.requireWithSeat(reservationRepository, reservationGroupId)
                .getFirst().getSeat().getSchedule().getStartAt();
        if (refundDeadlinePolicy.isClosed(showStartAt, now)) {
            log.warn("event={} orderId={} paymentId={} reservationGroupId={} reason={} showStartAt={}",
                    LogEvents.PAYMENT_CANCEL_REJECT, payment.getOrderId(), payment.getId(), reservationGroupId,
                    "REFUND_DEADLINE_PASSED", showStartAt);
            throw new IllegalStateException(refundDeadlinePolicy.rejectionMessage());
        }
    }

    /**
     * readonly 트랜잭션에서 CANCELING 결제의 원시 스냅샷을 만든다(Phase 3 보정 진입점).
     * CANCELING 이 아니면 null(이미 해소됐거나 애초에 취소 진행 중이 아님).
     * group/reservation lazy 를 트랜잭션 안에서 materialize 해 primitive 스냅샷만 밖으로 내보낸다
     * (엔티티 escape 시 LazyInitializationException 방지). {@code alreadyCanceled=false}.
     */
    @Transactional(readOnly = true)
    public CancelingPaymentSnapshot loadCancelingSnapshot(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.CANCELING) {
            return null;
        }

        Long reservationGroupId = payment.getReservationGroup().getId();
        Long ownerUserId = payment.getReservationGroup().getUser().getId();
        return toSnapshot(payment, reservationGroupId, ownerUserId);
    }

    /**
     * HOLD_MANUAL 결정을 락 하에서 CANCEL_REVIEW 로 격리한다(PG 호출 없음).
     * 락 후 여전히 CANCELING 일 때만 전이해 true, 이미 해소됐거나 없으면 무쓰기 false(멱등).
     * 그룹 CONFIRMED·좌석 BOOKED 는 그대로 둔다 — 환불 여부를 모르므로 좌석을 재판매하지 않는다.
     */
    @Transactional
    public boolean holdForReview(Long paymentId, PaymentReviewReason reason) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.CANCELING) {
            return false;
        }
        payment.holdForCancelReview(reason);
        log.error("event={} orderId={} paymentId={} reservationGroupId={} reason={} reviewReason={} paymentKeyMasked={}",
                LogEvents.PAYMENT_CANCEL_REJECT, payment.getOrderId(), payment.getId(),
                payment.getReservationGroup().getId(), "HOLD_MANUAL_CANCEL_REVIEW", reason,
                PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));
        return true;
    }

    /**
     * (2) write 트랜잭션에서 행 락을 다시 잡고 CANCELING 을 재확인한 뒤 결정을 적용한다.
     * <ul>
     *   <li>CANCELING 이 아니면 no-op(멱등) false — 이미 취소 완료됐거나 다른 경로가 상태를 바꾼 경우</li>
     *   <li>FINALIZE → payment.cancel + group.cancel + reservation.cancel + seat.releaseBooked 후 true</li>
     * </ul>
     * 이 메서드로는 FINALIZE 만 온다. HOLD_MANUAL 은 {@link #holdForReview}, CANCEL_AGAIN 은 오케스트레이터가 처리하므로
     * 두 분기는 도달 불가한 방어 코드(무쓰기 false)다.
     *
     * @return 실제로 CANCELED 로 전이했으면 true
     */
    @Transactional
    public boolean applyDecision(Long paymentId, CancelDecision decision, PaymentEventSource eventSource) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));

        if (payment.getStatus() != PaymentStatus.CANCELING) {
            // 재락 시점에 이미 취소 완료됐거나 상태가 바뀜 → 멱등 no-op.
            return false;
        }

        Long reservationGroupId = payment.getReservationGroup().getId();

        return switch (decision.action()) {
            case FINALIZE -> {
                List<Reservation> reservations = ReservationRepository.requireWithSeat(reservationRepository, payment.getReservationGroup().getId());
                applyCancellation(payment, reservations);
                paymentEventOutbox.append(PaymentEvent.canceled(payment, eventSource));
                log.info("event={} orderId={} paymentId={} reservationGroupId={} reason={} pgStatus={} paymentKeyMasked={}",
                        LogEvents.PAYMENT_CANCEL_SUCCESS, payment.getOrderId(), payment.getId(), reservationGroupId,
                        "FINALIZE", payment.getPgStatus(), PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));
                yield true;
            }
            // 방어 코드(도달 불가): HOLD_MANUAL 은 holdForReview, CANCEL_AGAIN 은 오케스트레이터가 처리한다. 무쓰기.
            case HOLD_MANUAL, CANCEL_AGAIN -> false;
        };
    }

    /** 결제의 현재 상태를 읽는다(동기 취소 경합 시 추측 대신 실제 상태를 응답하기 위함). */
    @Transactional(readOnly = true)
    public PaymentStatus findStatus(Long paymentId) {
        return paymentRepository.findById(paymentId)
                .map(Payment::getStatus)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));
    }

    private void verifyOwner(Payment payment, Long requesterUserId, Long reservationGroupId, Long ownerUserId) {
        if (ownerUserId == null || !Objects.equals(ownerUserId, requesterUserId)) {
            log.warn("event={} orderId={} paymentId={} reservationGroupId={} requesterUserId={} reason={} paymentKeyMasked={}",
                    LogEvents.PAYMENT_CANCEL_REJECT, payment.getOrderId(), payment.getId(), reservationGroupId,
                    requesterUserId, "FORBIDDEN_CANCEL_ACCESS", PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));
            throw new ForbiddenAccessException("잘못된 접근 입니다.");
        }
    }

    private void applyCancellation(Payment payment, List<Reservation> reservations) {
        Instant canceledAt = clock.instant();
        payment.cancel(canceledAt);
        payment.getReservationGroup().cancelWith(reservations, canceledAt);
    }

    private CancelingPaymentSnapshot toSnapshot(Payment payment, Long reservationGroupId, Long ownerUserId) {
        return new CancelingPaymentSnapshot(
                payment.getId(),
                payment.getOrderId(),
                reservationGroupId,
                payment.getPaymentKey(),
                payment.totalAmountWithVat(),
                payment.getCurrency(),
                ownerUserId,
                false
        );
    }
}
