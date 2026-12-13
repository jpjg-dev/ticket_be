package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.infrastructure.TossPaymentLookupResponse;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecoveryPolicyTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private RecoverySnapshot snapshot(boolean held) {
        return new RecoverySnapshot(1L, "order-1", "pay-key-1", NOW, 11000, "KRW", held);
    }

    // V14 전에 CONFIRMING 이 된 행: 승인 요청에 쓴 결제키가 저장돼 있지 않다.
    private RecoverySnapshot legacySnapshot() {
        return new RecoverySnapshot(1L, "order-1", null, NOW, 11000, "KRW", true);
    }

    private TossPaymentLookupResponse lookup(String status, String orderId, Integer amount, String currency) {
        return new TossPaymentLookupResponse("pay-key-1", orderId, status, "CARD", amount, currency);
    }

    @Test
    @DisplayName("decide: DONE + 전 필드 일치 + 좌석 유효 → APPROVE")
    void doneMatchHeldApprove() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("DONE", "order-1", 11000, "KRW"));

        assertEquals(RecoveryAction.APPROVE, decision.action());
        assertNull(decision.refundReason());
    }

    @Test
    @DisplayName("decide: DONE + 전 필드 일치 + 좌석 유실 → REFUND_THEN_FAIL(SEAT_UNAVAILABLE)")
    void doneMatchNotHeldRefund() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(false), lookup("DONE", "order-1", 11000, "KRW"));

        assertEquals(RecoveryAction.REFUND_THEN_FAIL, decision.action());
        assertEquals("SEAT_UNAVAILABLE", decision.refundReason());
    }

    @Test
    @DisplayName("decide: CANCELED → FAIL")
    void canceledFail() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("CANCELED", "order-1", 11000, "KRW"));

        assertEquals(RecoveryAction.FAIL, decision.action());
    }

    @Test
    @DisplayName("decide: IN_PROGRESS → RETRY_LATER")
    void inProgressRetryLater() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("IN_PROGRESS", "order-1", 11000, "KRW"));

        assertEquals(RecoveryAction.RETRY_LATER, decision.action());
    }

    @Test
    @DisplayName("decide: ABORTED → FAIL")
    void abortedFail() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("ABORTED", "order-1", 11000, "KRW"));

        assertEquals(RecoveryAction.FAIL, decision.action());
    }

    @Test
    @DisplayName("decide: 알 수 없는 PG 상태 → HOLD_MANUAL")
    void unknownStatusHoldManual() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("NEW_UNKNOWN_STATUS", "order-1", 11000, "KRW"));

        assertEquals(RecoveryAction.HOLD_MANUAL, decision.action());
    }

    @Test
    @DisplayName("decide: 저장된 결제키가 없는 기존 행의 DONE + orderId 불일치 → HOLD_MANUAL")
    void doneOrderIdMismatchHoldManual() {
        RecoveryDecision decision = RecoveryPolicy.decide(legacySnapshot(), lookup("DONE", "other-order", 11000, "KRW"));

        assertEquals(RecoveryAction.HOLD_MANUAL, decision.action());
    }

    @Test
    @DisplayName("#105 decide: 저장된 결제키가 다른 주문의 결제면 PG 상태·좌석과 무관하게 FAIL(환불 사유 없음)")
    void anotherOrdersPaymentFailsWithoutRefund() {
        for (String status : List.of("DONE", "IN_PROGRESS", "CANCELED", "NEW_UNKNOWN_STATUS")) {
            for (boolean held : List.of(true, false)) {
                assertEquals(RecoveryDecision.fail(),
                        RecoveryPolicy.decide(snapshot(held), lookup(status, "other-order", 11000, "KRW")), status + "/" + held);
            }
        }
    }

    @Test
    @DisplayName("#105 decide: PG 가 요청한 키가 아닌 결제를 돌려주거나 주문번호가 없으면 다른 주문으로 단정하지 않고 격리한다")
    void unexplainedMismatchIsNotTreatedAsAnotherOrder() {
        TossPaymentLookupResponse differentKey =
                new TossPaymentLookupResponse("pay-key-other", "other-order", "DONE", "CARD", 11000, "KRW");

        assertEquals(PaymentReviewReason.ORDER_ID_MISMATCH,
                RecoveryPolicy.decide(snapshot(true), differentKey).reviewReason());
        assertEquals(PaymentReviewReason.ORDER_ID_MISMATCH,
                RecoveryPolicy.decide(snapshot(true), lookup("DONE", null, 11000, "KRW")).reviewReason());
    }

    @Test
    @DisplayName("decide: DONE + orderId 일치 + 금액 불일치 → 자동 환불 없이 HOLD_MANUAL(PG_AMOUNT_MISMATCH)")
    void doneAmountMismatchHoldManual() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("DONE", "order-1", 9999, "KRW"));

        assertEquals(RecoveryAction.HOLD_MANUAL, decision.action());
        assertEquals(PaymentReviewReason.PG_AMOUNT_MISMATCH, decision.reviewReason());
        assertNull(decision.refundReason());
    }

    @Test
    @DisplayName("decide: DONE + orderId 일치 + 통화 불일치 → 자동 환불 없이 HOLD_MANUAL(PG_AMOUNT_MISMATCH)")
    void doneCurrencyMismatchHoldManual() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("DONE", "order-1", 11000, "USD"));

        assertEquals(RecoveryAction.HOLD_MANUAL, decision.action());
        assertEquals(PaymentReviewReason.PG_AMOUNT_MISMATCH, decision.reviewReason());
    }

    @Test
    @DisplayName("decide: 금액 불일치는 좌석 보류 여부와 무관하게 HOLD_MANUAL(돈이 빠진 건을 자동 환불·승인하지 않는다)")
    void amountMismatchHoldsEvenWhenSeatNotHeld() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(false), lookup("DONE", "order-1", 9999, "KRW"));

        assertEquals(RecoveryAction.HOLD_MANUAL, decision.action());
        assertEquals(PaymentReviewReason.PG_AMOUNT_MISMATCH, decision.reviewReason());
    }

    @Test
    @DisplayName("#88 decide: 보류 시간이 지났어도 좌석이 HELD(그룹·예약 PENDING)면 DONE + 일치 → APPROVE")
    void expiredHoldButSeatHeldApproves() {
        ReservationGroup group = group(NOW.minusSeconds(60));
        Reservation reservation = pendingHeldReservation(group, NOW.minusSeconds(60));
        assertTrue(group.isExpiredAt(NOW));

        boolean held = group.isSeatHoldIntact(List.of(reservation));
        RecoveryDecision decision = RecoveryPolicy.decide(
                new RecoverySnapshot(1L, "order-1", "pay-key-1", NOW, 11000, "KRW", held), lookup("DONE", "order-1", 11000, "KRW"));

        assertTrue(held);
        assertEquals(RecoveryAction.APPROVE, decision.action());
    }

    @Test
    @DisplayName("decide: 알 수 없는 PG 상태 HOLD_MANUAL 은 UNKNOWN_PG_STATUS 사유를 싣는다")
    void unknownStatusCarriesReviewReason() {
        RecoveryDecision decision = RecoveryPolicy.decide(snapshot(true), lookup("NEW_UNKNOWN_STATUS", "order-1", 11000, "KRW"));

        assertEquals(RecoveryAction.HOLD_MANUAL, decision.action());
        assertEquals(PaymentReviewReason.UNKNOWN_PG_STATUS, decision.reviewReason());
    }

    @Test
    @DisplayName("decide: 저장된 결제키가 없는 기존 행의 DONE + orderId 불일치 HOLD_MANUAL 은 ORDER_ID_MISMATCH 사유를 싣는다")
    void orderIdMismatchCarriesReviewReason() {
        RecoveryDecision decision = RecoveryPolicy.decide(legacySnapshot(), lookup("DONE", "other-order", 11000, "KRW"));

        assertEquals(RecoveryAction.HOLD_MANUAL, decision.action());
        assertEquals(PaymentReviewReason.ORDER_ID_MISMATCH, decision.reviewReason());
    }

    @Test
    @DisplayName("decide: 자동 결정(APPROVE/FAIL/RETRY/REFUND)은 수동 확인 사유가 없다")
    void automaticDecisionsHaveNoReviewReason() {
        assertNull(RecoveryPolicy.decide(snapshot(true), lookup("DONE", "order-1", 11000, "KRW")).reviewReason());
        assertNull(RecoveryPolicy.decide(snapshot(true), lookup("ABORTED", "order-1", 11000, "KRW")).reviewReason());
        assertNull(RecoveryPolicy.decide(snapshot(true), lookup("IN_PROGRESS", "order-1", 11000, "KRW")).reviewReason());
        assertNull(RecoveryPolicy.decide(snapshot(false), lookup("DONE", "order-1", 11000, "KRW")).reviewReason());
    }

    @Test
    @DisplayName("isSeatHoldIntact: 그룹·예약 PENDING + 좌석 HELD 면 true")
    void heldAllConditionsTrue() {
        ReservationGroup group = group(NOW.plusSeconds(300));
        Reservation reservation = pendingHeldReservation(group, NOW.plusSeconds(300));

        assertTrue(group.isSeatHoldIntact(List.of(reservation)));
    }

    @Test
    @DisplayName("isSeatHoldIntact: 그룹이 PENDING 아니면 false")
    void heldFalseWhenGroupNotPending() {
        ReservationGroup group = group(NOW.plusSeconds(300));
        Reservation reservation = pendingHeldReservation(group, NOW.plusSeconds(300));
        group.confirm();

        assertFalse(group.isSeatHoldIntact(List.of(reservation)));
    }

    @Test
    @DisplayName("isSeatHoldIntact: 예약이 PENDING 아니면 false")
    void heldFalseWhenReservationNotPending() {
        ReservationGroup group = group(NOW.plusSeconds(300));
        Reservation reservation = pendingHeldReservation(group, NOW.plusSeconds(300));
        reservation.confirm();

        assertFalse(group.isSeatHoldIntact(List.of(reservation)));
    }

    @Test
    @DisplayName("isSeatHoldIntact: 좌석이 HELD 아니면 false")
    void heldFalseWhenSeatNotHeld() {
        ReservationGroup group = group(NOW.plusSeconds(300));
        Reservation reservation = pendingHeldReservation(group, NOW.plusSeconds(300));
        reservation.getSeat().book();

        assertFalse(group.isSeatHoldIntact(List.of(reservation)));
    }

    @Test
    @DisplayName("#88 isSeatHoldIntact: 보류 시간(expiresAt)은 보지 않는다 — now 1ns 전·정확히 now·1ns 후·한참 전 모두 상태가 유효하면 true")
    void holdIgnoresExpiryTime() {
        for (Instant expiresAt : List.of(NOW.minusNanos(1), NOW, NOW.plusNanos(1), NOW.minusSeconds(600))) {
            ReservationGroup group = group(expiresAt);
            assertTrue(group.isSeatHoldIntact(List.of(pendingHeldReservation(group, NOW))), expiresAt.toString());
        }
    }

    @Test
    @DisplayName("isSeatHoldIntact: 예약이 하나도 없으면 보류도 없다(false)")
    void heldFalseWhenNoReservations() {
        assertFalse(group(NOW.plusSeconds(300)).isSeatHoldIntact(List.of()));
    }

    @Test
    @DisplayName("isSeatHoldIntact: 예약 여럿 중 하나만 PENDING 이 아니어도 false(전부 조건)")
    void heldFalseWhenAnyReservationNotPending() {
        ReservationGroup group = group(NOW.plusSeconds(300));
        Reservation first = pendingHeldReservation(group, NOW.plusSeconds(300));
        Reservation second = pendingHeldReservation(group, NOW.plusSeconds(300));
        second.confirm();

        assertFalse(group.isSeatHoldIntact(List.of(first, second)));
    }

    @Test
    @DisplayName("isSeatHoldIntact: 좌석 여럿 중 하나만 HELD 가 아니어도 false(전부 조건)")
    void heldFalseWhenAnySeatNotHeld() {
        ReservationGroup group = group(NOW.plusSeconds(300));
        Reservation first = pendingHeldReservation(group, NOW.plusSeconds(300));
        Reservation second = pendingHeldReservation(group, NOW.plusSeconds(300));
        second.getSeat().release();

        assertFalse(group.isSeatHoldIntact(List.of(first, second)));
    }

    private ReservationGroup group(Instant expiresAt) {
        User user = new User("user@test.com", "password", "name", LocalDateTime.now());
        return new ReservationGroup(user, expiresAt.minusSeconds(600), expiresAt);
    }

    private Reservation pendingHeldReservation(ReservationGroup group, Instant expiresAt) {
        Event event = new Event("공연", "설명", "장소", LocalDateTime.now(), LocalDateTime.now().plusDays(1));
        Schedule schedule = new Schedule(
                event,
                LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2),
                LocalDateTime.now()
        );
        Seat seat = new Seat(schedule, "A-1", "VIP", 10000, LocalDateTime.now());
        seat.hold();
        return new Reservation(seat, group, java.time.Instant.now());
    }
}
