package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.payment.application.event.PaymentEvent;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPayment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * 보정의 DB 트랜잭션 경계만 담당한다. 외부 PG 호출(환불 등)은 이 계층에 두지 않는다.
 * (1) readonly 스냅샷 로드, (4) 락 하 결정 적용의 두 트랜잭션으로 분리한다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentRecoveryTransactionService {

    private final PaymentRepository paymentRepository;
    private final ReservationRepository reservationRepository;
    private final PaymentEventOutbox paymentEventOutbox;
    private final Clock clock;

    /**
     * (1) readonly 트랜잭션에서 CONFIRMING 결제의 원시 스냅샷을 만든다.
     * CONFIRMING 이 아니면 null. 엔티티/컬렉션은 트랜잭션 밖으로 흘리지 않는다.
     */
    @Transactional(readOnly = true)
    public RecoverySnapshot loadRecoverySnapshot(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.CONFIRMING) {
            return null;
        }

        List<Reservation> reservations =
                reservationRepository.findByReservationGroupIdWithSeat(payment.getReservationGroup().getId());
        // 좌석 보류 유효 판단은 정상 승인(applyApproved)과 같은 단일 출처를 쓴다. 보류 시간은 보지 않는다(CONFIRMING 보호).
        boolean reservationHeld = payment.getReservationGroup().isSeatHoldIntact(reservations);

        return new RecoverySnapshot(
                payment.getId(),
                payment.getOrderId(),
                payment.totalAmountWithVat(),
                payment.getCurrency(),
                reservationHeld
        );
    }

    /**
     * HOLD_MANUAL 결정을 락 하에서 CONFIRM_REVIEW 로 격리한다(PG 호출 없음).
     * 락 후 여전히 CONFIRMING 일 때만 전이해 true, 이미 해소됐거나 없으면 무쓰기 false(멱등).
     * 예약/좌석은 건드리지 않는다 — 돈이 빠졌는지 모르므로 좌석을 HELD 로 잡아둔 채 관리자에게 넘긴다.
     */
    @Transactional
    public boolean holdForReview(Long paymentId, PaymentReviewReason reason) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.CONFIRMING) {
            return false;
        }
        payment.holdForConfirmReview(reason);
        // 실제 전이가 일어난 경우에만 남긴다(경합 NOOP 은 로그 없음). 취소 측 holdForReview 와 대칭.
        log.error("CONFIRMING payment moved to CONFIRM_REVIEW for manual review. paymentId={} orderId={} reviewReason={}",
                payment.getId(), payment.getOrderId(), reason);
        return true;
    }

    /**
     * (4) write 트랜잭션에서 행 락을 다시 잡고 결정을 적용한다.
     * 환불 호출은 이미 외부에서 끝난 상태로 진입한다(REFUND_THEN_FAIL 은 여기서 실패 처리만).
     */
    @Transactional
    public RecoveryOutcome applyDecision(Long paymentId, RecoveryDecision decision, PaymentGatewayPayment lookup) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.CONFIRMING) {
            return RecoveryOutcome.NOOP_NOT_CONFIRMING;
        }

        List<Reservation> reservations =
                reservationRepository.findByReservationGroupIdWithSeat(payment.getReservationGroup().getId());

        switch (decision.action()) {
            case APPROVE -> {
                Instant approvedAt = clock.instant();
                // 스냅샷 시점 이후 좌석이 유실됐을 수 있으므로 락 하에서 다시 검증한다(스냅샷과 같은 판단 함수).
                if (!payment.getReservationGroup().isSeatHoldIntact(reservations)) {
                    log.warn("Seat lost before approval apply, deferring to next cycle. paymentId={} orderId={}",
                            payment.getId(), payment.getOrderId());
                    return RecoveryOutcome.SEAT_LOST_DEFERRED;
                }
                applyApproval(payment, reservations, lookup.paymentKey(), lookup.method(), lookup.status(), approvedAt);
                paymentEventOutbox.append(PaymentEvent.approved(payment, PaymentEventSource.RECOVERY));
                log.info("Recovered CONFIRMING payment. paymentId={} orderId={} pgStatus={}",
                        payment.getId(), payment.getOrderId(), lookup.status());
                return RecoveryOutcome.APPROVED;
            }
            case FAIL -> {
                failAndRelease(payment, reservations);
                log.warn("Failed CONFIRMING payment after PG lookup. paymentId={} orderId={} pgStatus={}",
                        payment.getId(), payment.getOrderId(), lookup.status());
                return RecoveryOutcome.FAILED_RELEASED;
            }
            case REFUND_THEN_FAIL -> {
                failAndRelease(payment, reservations);
                log.warn("Refunded CONFIRMING payment then failed. paymentId={} orderId={} reason={} pgStatus={}",
                        payment.getId(), payment.getOrderId(), decision.refundReason(), lookup.status());
                return RecoveryOutcome.REFUNDED_FAILED;
            }
            default -> {
                // 방어 코드(도달 불가): HOLD_MANUAL 은 오케스트레이터가 holdForReview 로 격리한다.
                // 전이 없이 HELD_MANUAL 을 반환하면 held_manual 지표가 부풀므로 무쓰기 NOOP 으로 답한다.
                return RecoveryOutcome.NOOP_NOT_CONFIRMING;
            }
        }
    }

    private void applyApproval(
            Payment payment,
            List<Reservation> reservations,
            String paymentKey,
            String method,
            String pgStatus,
            Instant approvedAt
    ) {
        payment.approve(paymentKey, method, pgStatus, approvedAt);
        payment.getReservationGroup().confirm();
        reservations.forEach(reservation -> {
            reservation.confirm();
            reservation.getSeat().book();
        });
    }

    // 결제는 실패로, 보류는 풀어 준다. 좌석 유실(SEAT_UNAVAILABLE) 방어 분기는 보류가 이미 깨진 상태에서 들어오므로
    // 아직 원래 상태인 것만 도메인 메서드로 전이한다. 무조건 전이하면 전이 예외로 CONFIRMING 이 남고, 다음 주기 조회는
    // (전액 환불돼) CANCELED → FAIL 결정이 되지만 같은 전이 예외가 매 주기 반복돼 수렴하지 못한다.
    // 좌석 해제는 우리 예약의 전이에 묶는다: 우리 예약이 PENDING 일 때만 좌석 HELD 를 풀어 준다. 활성 좌석 유니크
    // (V7 uk_reservations_active_seat) 때문에 우리 예약이 PENDING 이면 그 HELD 는 우리 것이다. 우리 예약이 이미
    // PENDING 이 아니면 좌석 HELD 는 다른 사람의 보류일 수 있어 건드리지 않는다.
    private void failAndRelease(Payment payment, List<Reservation> reservations) {
        payment.fail();
        ReservationGroup group = payment.getReservationGroup();
        boolean skipped = false;
        if (group.getStatus() == ReservationGroupStatus.PENDING) {
            group.expire();
        } else {
            skipped = true;
        }
        for (Reservation reservation : reservations) {
            if (reservation.getStatus() != ReservationStatus.PENDING) {
                skipped = true;
                continue;
            }
            reservation.expire();
            if (reservation.getSeat().getStatus() == SeatStatus.HELD) {
                reservation.getSeat().release();
            } else {
                skipped = true;
            }
        }
        if (skipped) {
            // 정상 흐름(CONFIRMING 은 만료에서 보호)에선 생기지 않는 상태다. 사람이 볼 수 있게 남긴다.
            log.error("Payment failed with skipped hold transitions. paymentId={} orderId={} groupStatus={} reservations={}",
                    payment.getId(), payment.getOrderId(), group.getStatus(),
                    reservations.stream()
                            .map(reservation -> reservation.getId() + ":" + reservation.getStatus() + "/" + reservation.getSeat().getStatus())
                            .toList());
        }
    }
}
