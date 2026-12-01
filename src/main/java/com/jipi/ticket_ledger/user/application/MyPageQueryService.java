package com.jipi.ticket_ledger.user.application;

import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.user.application.model.ResponseMyPageDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class MyPageQueryService {

    private final ReservationRepository reservationRepository;
    private final PaymentRepository paymentRepository;
    private final MyPageResponseMapper responseMapper;

    @Transactional(readOnly = true)
    public ResponseMyPageDTO getUserInfo(Long userId, Long principalUserId) {
        // 본인 것만 조회한다. 불일치는 결제 쪽과 같은 403(ForbiddenAccessException) — 존재 여부와 무관하게 같은 응답이라
        // 사용자 id 를 열거할 수 없다. 본인(principal)은 인증 필터가 존재·ACTIVE 를 이미 확인했으므로 존재 확인 쿼리는 두지 않는다.
        if (!userId.equals(principalUserId)) {
            log.warn("event={} requestedUserId={} principalUserId={} reason={}",
                    LogEvents.USER_MYPAGE_REJECT, userId, principalUserId, "FORBIDDEN_MYPAGE_ACCESS");
            throw new ForbiddenAccessException("잘못된 접근 입니다.");
        }

        List<Reservation> reservations = reservationRepository.findByReservationGroupUserIdAndReservationGroupStatusIn(
                userId,
                List.of(ReservationGroupStatus.CONFIRMED, ReservationGroupStatus.CANCELED),
                Sort.by(Sort.Direction.DESC, "id")
        );
        List<Payment> payments = paymentRepository.findByReservationGroupUserIdAndStatusIn(
                userId,
                List.of(PaymentStatus.APPROVED, PaymentStatus.CANCELING, PaymentStatus.CANCEL_REVIEW, PaymentStatus.CANCELED),
                Sort.by(Sort.Direction.DESC, "requestedAt")
        );
        return responseMapper.toResponse(reservations, payments);
    }
}
