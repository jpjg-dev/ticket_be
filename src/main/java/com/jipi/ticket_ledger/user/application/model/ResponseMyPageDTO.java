package com.jipi.ticket_ledger.user.application.model;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

public record ResponseMyPageDTO(
        List<ReservationGroupItem> reservations,
        List<PaymentItem> payments
) {
    public record ReservationGroupItem(
            Long reservationGroupId,
            String status,
            String eventTitle,
            String venue,
            LocalDateTime scheduleStartAt,
            List<SeatItem> seats
    ) {
    }

    public record SeatItem(
            String seatNumber,
            String seatGrade
    ) {
    }

    public record PaymentItem(
            Long reservationGroupId,
            Long paymentId,
            String status,
            // 좌석 합계(부가세 제외). 하위 호환으로 유지.
            Integer amount,
            // 실제 결제액(부가세 포함) = payments.total_amount 스냅샷.
            Integer totalAmount,
            String method,
            Instant requestedAt,
            List<SeatItem> seats
    ) {
    }
}
