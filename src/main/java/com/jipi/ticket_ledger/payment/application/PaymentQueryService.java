package com.jipi.ticket_ledger.payment.application;

import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentQueryService {

    private final PaymentRepository paymentRepository;
    private final ReservationRepository reservationRepository;

    @Transactional(readOnly = true)
    public Payment getPayment(Long paymentId) {
        return paymentRepository.findById(paymentId)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));
    }

    /**
     * 주문(결제)의 소유자가 요청자인지 확인한다. 없는 주문은 404, 요청자가 없거나 다르면 403(ForbiddenAccessException).
     * 소유자는 바뀌지 않으므로 이후 승인 트랜잭션에서 다시 확인하지 않는다.
     */
    @Transactional(readOnly = true)
    public void verifyOrderOwner(String orderId, Long requesterUserId) {
        Long ownerUserId = paymentRepository.findOwnerUserIdByOrderId(orderId)
                .orElseThrow(() -> new EntityNotFoundException("결제를 찾을 수 없습니다."));
        if (requesterUserId == null || !Objects.equals(ownerUserId, requesterUserId)) {
            // cancel 거부와 같은 형식으로 남겨 BOLA 시도를 추적한다(GlobalExceptionHandler 는 사유 로그를 호출부에 맡긴다).
            log.warn("event={} orderId={} requesterUserId={} reason={}",
                    LogEvents.PAYMENT_CONFIRM_REJECT, orderId, requesterUserId, "FORBIDDEN_CONFIRM_ACCESS");
            throw new ForbiddenAccessException("잘못된 접근 입니다.");
        }
    }

    @Transactional(readOnly = true)
    public List<Reservation> getReservations(Payment payment) {
        return getReservations(payment.getReservationGroup().getId());
    }

    @Transactional(readOnly = true)
    public List<Reservation> getReservations(Long reservationGroupId) {
        List<Reservation> reservations = reservationRepository.findByReservationGroupIdWithSeat(reservationGroupId);
        if (reservations.isEmpty()) {
            throw new EntityNotFoundException("예매를 찾을 수 없습니다.");
        }
        return reservations;
    }
}
