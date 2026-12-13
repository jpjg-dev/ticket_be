package com.jipi.ticket_ledger.payment.application.confirm;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPayment;
import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.global.log.PaymentLogFormatter;
import com.jipi.ticket_ledger.payment.application.event.PaymentEvent;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentConfirmTransactionService {

    private final PaymentRepository paymentRepository;
    private final ReservationRepository reservationRepository;
    private final PaymentConfirmValidator paymentConfirmValidator;
    private final PaymentEventOutbox paymentEventOutbox;
    private final Clock clock;

    @Transactional(readOnly = true)
    public Payment getPayment(String orderId) {
        return paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));
    }

    @Transactional
    public ConfirmingPayment markConfirming(String paymentKey, String orderId, Integer amount) {
        Payment payment = paymentRepository.findByOrderIdForUpdate(orderId)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));

        List<Reservation> reservations = ReservationRepository.requireWithSeat(reservationRepository, payment.getReservationGroup().getId());
        Long reservationGroupId = payment.getReservationGroup().getId();
        log.info("event={} orderId={} paymentId={} reservationGroupId={} reason={} paymentKeyMasked={}",
                LogEvents.PAYMENT_CONFIRM_START, orderId, payment.getId(), reservationGroupId, "REQUEST",
                PaymentLogFormatter.maskPaymentKey(paymentKey));

        if (payment.getStatus() == PaymentStatus.APPROVED) {
            log.info("event={} orderId={} paymentId={} reservationGroupId={} reason={} pgStatus={} paymentKeyMasked={}",
                    LogEvents.PAYMENT_CONFIRM_SUCCESS, orderId, payment.getId(), reservationGroupId,
                    payment.getPgStatus(), payment.getPgStatus(), PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));
            return ConfirmingPayment.alreadyApproved(payment.getId(), orderId, reservationGroupId);
        }

        if (payment.getStatus() == PaymentStatus.CONFIRMING) {
            // 처음 요청한 키로만 다시 들어올 수 있다. 저장된 키가 없는 기존 행(V14 전)은 확인할 수 없어 거절하고 보정에 맡긴다.
            if (!Objects.equals(payment.getRequestedPaymentKey(), paymentKey)) {
                log.warn("event={} orderId={} paymentId={} reservationGroupId={} reason={} paymentKeyMasked={}",
                        LogEvents.PAYMENT_CONFIRM_REJECT, orderId, payment.getId(), reservationGroupId,
                        "CONFIRMING_PAYMENT_KEY_MISMATCH", PaymentLogFormatter.maskPaymentKey(paymentKey));
                throw new ConfirmingPaymentKeyMismatchException();
            }
            return ConfirmingPayment.from(payment);
        }

        Instant confirmingAt = clock.instant();
        paymentConfirmValidator.validate(paymentKey, orderId, amount, payment, reservations, confirmingAt);

        payment.confirming(paymentKey, confirmingAt);
        return ConfirmingPayment.from(payment);
    }

    @Transactional
    public Payment applyApproved(ConfirmingPayment confirmingPayment, PaymentGatewayPayment approval) {
        Payment payment = paymentRepository.findByOrderIdForUpdate(confirmingPayment.orderId())
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));

        if (payment.getStatus() == PaymentStatus.APPROVED) {
            return payment;
        }

        if (payment.getStatus() != PaymentStatus.CONFIRMING) {
            throw new IllegalStateException("승인 진행 중인 결제만 확정할 수 있습니다.");
        }

        List<Reservation> reservations = ReservationRepository.requireWithSeat(reservationRepository, payment.getReservationGroup().getId());
        // 보정과 같은 좌석 보류 유효 판단. 보류 시간이 지나도 CONFIRMING 진입 뒤라 좌석이 보호되므로 승인한다.
        // 좌석이 실제로 HELD 가 아니면 확정하지 않고 CONFIRMING 으로 남긴다 → 컨트롤러 동기 재조회·보정이 같은 판단으로 처리한다.
        if (!payment.getReservationGroup().isSeatHoldIntact(reservations)) {
            // PG 승인(돈이 빠짐) 뒤의 거절이라 반드시 흔적을 남긴다. 이후 컨트롤러 동기 재조회·보정이 환불로 정리한다.
            log.error("Approved by PG but seat hold is not intact, leaving CONFIRMING for recovery. orderId={} paymentId={} groupStatus={}",
                    confirmingPayment.orderId(), payment.getId(), payment.getReservationGroup().getStatus());
            throw new IllegalStateException("좌석 보류가 유효하지 않아 결제를 확정할 수 없습니다.");
        }
        payment.approve(approval.paymentKey(), approval.method(), approval.status(), clock.instant());
        payment.getReservationGroup().confirmWith(reservations);
        paymentEventOutbox.append(PaymentEvent.approved(payment, PaymentEventSource.NORMAL));

        log.info("event={} orderId={} paymentId={} reservationGroupId={} reason={} pgStatus={} paymentKeyMasked={}",
                LogEvents.PAYMENT_CONFIRM_SUCCESS, confirmingPayment.orderId(), payment.getId(),
                payment.getReservationGroup().getId(), approval.status(), approval.status(),
                PaymentLogFormatter.maskPaymentKey(payment.getPaymentKey()));

        return payment;
    }
}
