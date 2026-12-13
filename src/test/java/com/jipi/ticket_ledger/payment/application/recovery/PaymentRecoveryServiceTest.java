package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.payment.application.observability.PaymentRecoveryMetrics;
import com.jipi.ticket_ledger.payment.application.cancel.CancelOutcome;
import com.jipi.ticket_ledger.payment.application.cancel.PaymentCancelService;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayCircuitState;
import com.jipi.ticket_ledger.payment.infrastructure.TossPaymentLookupResponse;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentRecoveryServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Long PAYMENT_ID = 10L;

    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final PaymentGateway paymentGateway = mock(PaymentGateway.class);
    private final PaymentGatewayCircuitState paymentGatewayCircuitState = mock(PaymentGatewayCircuitState.class);
    private final PaymentRecoveryTransactionService transactionService = mock(PaymentRecoveryTransactionService.class);
    private final PaymentCancelService paymentCancelService = mock(PaymentCancelService.class);
    private final PaymentRecoveryMetrics metrics = mock(PaymentRecoveryMetrics.class);
    private final PaymentRecoveryService service = new PaymentRecoveryService(
            paymentRepository, paymentGateway, paymentGatewayCircuitState, transactionService, paymentCancelService, metrics,
            new PaymentRecoverySchedulerProperties(60_000L, 20, 60_000L, Duration.ofMinutes(30)),
            Clock.fixed(NOW, ZoneOffset.UTC));

    private RecoverySnapshot snapshot(boolean held) {
        return new RecoverySnapshot(PAYMENT_ID, "order-1", "pay-key-1", NOW, 11000, "KRW", held);
    }

    private TossPaymentLookupResponse lookup(String status, String orderId) {
        return new TossPaymentLookupResponse("pay-key-1", orderId, status, "CARD", 11000, "KRW");
    }

    @Test
    @DisplayName("recover REFUND_THEN_FAIL: 멱등키로 cancel 호출 후 applyDecision 을 호출한다")
    void recoverRefundThenApply() {
        TossPaymentLookupResponse lookup = lookup("DONE", "order-1");
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(false));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenReturn(lookup);
        when(transactionService.applyDecision(eq(PAYMENT_ID), any(), eq(lookup)))
                .thenReturn(RecoveryOutcome.REFUNDED_FAILED);

        RecoveryOutcome outcome = service.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.REFUNDED_FAILED, outcome);
        verify(paymentGateway).cancel("pay-key-1", "SEAT_UNAVAILABLE", "KRW", "cancel:10");
        verify(transactionService).applyDecision(
                eq(PAYMENT_ID), eq(RecoveryDecision.refundThenFail("SEAT_UNAVAILABLE")), eq(lookup));
        verify(metrics).record(RecoveryOutcome.REFUNDED_FAILED);
    }

    @Test
    @DisplayName("recover REFUND_THEN_FAIL: cancel 실패 시 applyDecision 미호출 + REFUND_PENDING + 환불실패 기록")
    void recoverRefundFailsKeepsConfirming() {
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(false));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenReturn(lookup("DONE", "order-1"));
        when(paymentGateway.cancel(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new PaymentGatewayException("timeout"));

        RecoveryOutcome outcome = service.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.REFUND_PENDING, outcome);
        verify(transactionService, never()).applyDecision(any(), any(), any());
        verify(metrics).record(RecoveryOutcome.REFUND_PENDING);
    }

    @Test
    @DisplayName("recover APPROVE: cancel 을 호출하지 않고 applyDecision 만 호출한다")
    void recoverApproveNoCancel() {
        TossPaymentLookupResponse lookup = lookup("DONE", "order-1");
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(true));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenReturn(lookup);
        when(transactionService.applyDecision(eq(PAYMENT_ID), any(), eq(lookup)))
                .thenReturn(RecoveryOutcome.APPROVED);

        RecoveryOutcome outcome = service.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.APPROVED, outcome);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(transactionService).applyDecision(eq(PAYMENT_ID), eq(RecoveryDecision.approve()), eq(lookup));
    }

    @Test
    @DisplayName("recover HOLD_MANUAL: cancel/applyDecision 없이 사유와 함께 holdForReview 로 격리하고 held_manual 을 1회 기록한다")
    void recoverHoldManual() {
        // 주문 불일치 격리는 저장된 결제키가 없는 기존 행(orderId 조회)에만 남는다(#105).
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID))
                .thenReturn(new RecoverySnapshot(PAYMENT_ID, "order-1", null, NOW, 11000, "KRW", true));
        when(paymentGateway.getPaymentByOrderId("order-1")).thenReturn(lookup("DONE", "other-order"));
        when(transactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.ORDER_ID_MISMATCH)).thenReturn(true);

        RecoveryOutcome outcome = service.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.HELD_MANUAL, outcome);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(transactionService, never()).applyDecision(any(), any(), any());
        verify(transactionService).holdForReview(PAYMENT_ID, PaymentReviewReason.ORDER_ID_MISMATCH);
        verify(metrics).record(RecoveryOutcome.HELD_MANUAL);
    }

    @Test
    @DisplayName("recover HOLD_MANUAL: 락 후 이미 CONFIRMING 이 아니면(경합) NOOP 이며 held_manual 을 기록하지 않는다")
    void recoverHoldManualRaceIsNoop() {
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(true));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenReturn(lookup("NEW_UNKNOWN_STATUS", "order-1"));
        when(transactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.UNKNOWN_PG_STATUS)).thenReturn(false);

        RecoveryOutcome outcome = service.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.NOOP_NOT_CONFIRMING, outcome);
        verify(metrics).record(RecoveryOutcome.NOOP_NOT_CONFIRMING);
        verify(metrics, never()).record(RecoveryOutcome.HELD_MANUAL);
    }

    @Test
    @DisplayName("recover PG 처리 중: CONFIRMING을 유지하고 applyDecision을 호출하지 않는다")
    void recoverPgProcessingKeepsConfirming() {
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(true));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenReturn(lookup("IN_PROGRESS", "order-1"));

        RecoveryOutcome outcome = service.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.PG_PROCESSING, outcome);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(transactionService, never()).applyDecision(any(), any(), any());
        verify(metrics).record(RecoveryOutcome.PG_PROCESSING);
    }

    @Test
    @DisplayName("recover R3 자가치유: 환불 성공 후 크래시로 CONFIRMING 잔존 → 2차 조회가 CANCELED면 재환불 없이 FAIL")
    void recoverSelfHealsAfterRefundCrash() {
        TossPaymentLookupResponse canceledLookup = lookup("CANCELED", "order-1");
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(false));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenReturn(canceledLookup);
        when(transactionService.applyDecision(eq(PAYMENT_ID), any(), eq(canceledLookup)))
                .thenReturn(RecoveryOutcome.FAILED_RELEASED);

        RecoveryOutcome outcome = service.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.FAILED_RELEASED, outcome);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(transactionService).applyDecision(eq(PAYMENT_ID), eq(RecoveryDecision.fail()), eq(canceledLookup));
    }

    @Test
    @DisplayName("배치 대상: CONFIRMING 은 now - grace 이전 진입분만, 배치 크기만큼 첫 페이지로 조회한다")
    void staleConfirmingQueryUsesNowMinusGraceAndBatchSize() {
        when(paymentRepository.findStaleConfirmingIds(NOW.minus(Duration.ofMinutes(10)), 0L, PageRequest.of(0, 20)))
                .thenReturn(List.of(1L, 2L));

        List<Long> ids = service.findStaleConfirmingPaymentIds(Duration.ofMinutes(10), 20);

        assertEquals(List.of(1L, 2L), ids);
        verify(paymentRepository).findStaleConfirmingIds(NOW.minus(Duration.ofMinutes(10)), 0L, PageRequest.of(0, 20));
    }

    @Test
    @DisplayName("배치 대상: CANCELING 은 now - grace 이전 진입분만, 배치 크기만큼 첫 페이지로 조회한다")
    void staleCancelingQueryUsesNowMinusGraceAndBatchSize() {
        when(paymentRepository.findStaleCancelingIds(NOW.minus(Duration.ofMinutes(10)), 0L, PageRequest.of(0, 20)))
                .thenReturn(List.of(3L));

        List<Long> ids = service.findStaleCancelingPaymentIds(Duration.ofMinutes(10), 20);

        assertEquals(List.of(3L), ids);
        verify(paymentRepository).findStaleCancelingIds(NOW.minus(Duration.ofMinutes(10)), 0L, PageRequest.of(0, 20));
    }

    @Test
    @DisplayName("배치: recover 중 조회가 RestClientException → LOOKUP_UNRESOLVED 로 실패 집계, 배치 중단 없음")
    void batchLookupFailsCountsFailed() {
        when(paymentRepository.findStaleConfirmingIds(any(), anyLong(), any())).thenReturn(List.of(PAYMENT_ID));
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(true));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenThrow(new PaymentGatewayException("timeout"));

        int recovered = service.reconcileStaleConfirmingPayments(Duration.ZERO, 20);

        assertEquals(0, recovered);
        verify(metrics).record(RecoveryOutcome.LOOKUP_UNRESOLVED);
    }

    @Test
    @DisplayName("배치: recover 가 예상 못 한 예외를 던지면 배치가 격리하고 배치 예외 카운터를 올린다")
    void batchIsolatesUnexpectedException() {
        when(paymentRepository.findStaleConfirmingIds(any(), anyLong(), any())).thenReturn(List.of(PAYMENT_ID));
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenThrow(new RuntimeException("boom"));

        int recovered = service.reconcileStaleConfirmingPayments(Duration.ZERO, 20);

        assertEquals(0, recovered);
        verify(metrics).recordBatchException("confirm");
    }

    @Test
    @DisplayName("cancel 배치: recoverCanceling 위임 + per-item 예외격리(한 건 throw 해도 나머지 진행 + failed 카운터)")
    void cancelBatchDelegatesAndIsolatesFailure() {
        when(paymentRepository.findStaleCancelingIds(any(), anyLong(), any())).thenReturn(List.of(1L, 2L));
        when(paymentCancelService.recoverCanceling(1L)).thenThrow(new RuntimeException("boom"));
        when(paymentCancelService.recoverCanceling(2L)).thenReturn(CancelOutcome.CANCELED);

        int recovered = service.reconcileStaleCancelingPayments(Duration.ZERO, 20);

        assertEquals(1, recovered);
        verify(paymentCancelService).recoverCanceling(1L);
        verify(paymentCancelService).recoverCanceling(2L);
        verify(metrics).recordBatchException("cancel");
    }

    @Test
    @DisplayName("배치 중 lookup breaker가 OPEN으로 바뀌면 남은 결제는 호출하지 않는다")
    void batchStopsRemainingPaymentsWhenLookupCircuitOpens() {
        when(paymentRepository.findStaleConfirmingIds(any(), anyLong(), any())).thenReturn(List.of(1L, 2L, 3L));
        when(paymentGatewayCircuitState.isLookupCircuitOpen()).thenReturn(false, true);
        when(transactionService.loadRecoverySnapshot(1L)).thenThrow(new RuntimeException("opens circuit"));

        int recovered = service.reconcileStaleConfirmingPayments(Duration.ZERO, 20);

        assertEquals(0, recovered);
        verify(transactionService).loadRecoverySnapshot(1L);
        verify(transactionService, never()).loadRecoverySnapshot(2L);
        verify(transactionService, never()).loadRecoverySnapshot(3L);
    }

    @Test
    @DisplayName("updateBacklogGauges: CONFIRMING/CANCELING countByStatus 를 metric 에 반영한다")
    void updateBacklogGaugesReflectsCounts() {
        when(paymentRepository.countByStatus(com.jipi.ticket_ledger.payment.domain.PaymentStatus.CONFIRMING)).thenReturn(3L);
        when(paymentRepository.countByStatus(com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCELING)).thenReturn(5L);

        service.updateBacklogGauges();

        verify(metrics).updateBacklog(3L, 5L);
        // 대상이 없으면 체류 시간은 0
        verify(metrics).updateOldestAge(0L, 0L);
    }

    @Test
    @DisplayName("updateBacklogGauges: 가장 오래된 CONFIRMING/CANCELING 진입 시각으로 체류 시간(초)을 계산한다")
    void updateBacklogGaugesReflectsOldestAge() {
        when(paymentRepository.findOldestConfirmingAt()).thenReturn(Optional.of(NOW.minusSeconds(900)));
        when(paymentRepository.findOldestCancelingAt()).thenReturn(Optional.of(NOW.minusSeconds(30)));

        service.updateBacklogGauges();

        verify(metrics).updateOldestAge(900L, 30L);
    }

    @Test
    @DisplayName("updateBacklogGauges: CONFIRM_REVIEW/CANCEL_REVIEW 건수를 review backlog 로 반영한다")
    void updateBacklogGaugesReflectsReviewCounts() {
        when(paymentRepository.countByStatus(com.jipi.ticket_ledger.payment.domain.PaymentStatus.CONFIRM_REVIEW)).thenReturn(2L);
        when(paymentRepository.countByStatus(com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCEL_REVIEW)).thenReturn(1L);

        service.updateBacklogGauges();

        verify(metrics).updateReviewBacklog(2L, 1L);
    }

    @Test
    @DisplayName("동기경로: 조회 RestClientException → handled=true (CONFIRMING 유지, 스케줄러 위임)")
    void syncLookupFailsHandledTrue() {
        Payment payment = confirmingPayment("order-1");
        when(paymentRepository.findByOrderId("order-1")).thenReturn(Optional.of(payment));
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(true));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenThrow(new PaymentGatewayException("timeout"));

        PaymentRecoveryService.SyncReconcileResult result =
                service.reconcileConfirmingPaymentByOrderId("order-1", false);

        assertTrue(result.handled());
    }

    @Test
    @DisplayName("동기경로: 환불 RestClientException → handled=true")
    void syncRefundFailsHandledTrue() {
        Payment payment = confirmingPayment("order-1");
        when(paymentRepository.findByOrderId("order-1")).thenReturn(Optional.of(payment));
        when(transactionService.loadRecoverySnapshot(PAYMENT_ID)).thenReturn(snapshot(false));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1")).thenReturn(lookup("DONE", "order-1"));
        when(paymentGateway.cancel(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new PaymentGatewayException("timeout"));

        PaymentRecoveryService.SyncReconcileResult result =
                service.reconcileConfirmingPaymentByOrderId("order-1", false);

        assertTrue(result.handled());
    }

    @Test
    @DisplayName("동기경로: CONFIRMING 아님 → handled=false, PG 조회하지 않음")
    void syncNotConfirmingHandledFalse() {
        Payment payment = approvedPayment("order-1");
        when(paymentRepository.findByOrderId("order-1")).thenReturn(Optional.of(payment));

        PaymentRecoveryService.SyncReconcileResult result =
                service.reconcileConfirmingPaymentByOrderId("order-1", false);

        assertFalse(result.handled());
        verify(transactionService, never()).loadRecoverySnapshot(any());
        verify(paymentGateway, never()).getPaymentByOrderId(anyString());
        verify(paymentGateway, never()).getPaymentByPaymentKey(anyString());
    }

    private Payment confirmingPayment(String orderId) {
        Payment payment = new Payment(newGroup(), 10000, NOW, orderId, "KRW");
        payment.confirming("pay-key-1", java.time.Instant.now());
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        return payment;
    }

    private Payment approvedPayment(String orderId) {
        Payment payment = new Payment(newGroup(), 10000, NOW, orderId, "KRW");
        payment.confirming("pay-key-1", java.time.Instant.now());
        payment.approve("pay-key-1", "CARD", "DONE", java.time.Instant.now());
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        return payment;
    }

    private ReservationGroup newGroup() {
        User user = new User("user@test.com", "password", "name", LocalDateTime.now());
        return new ReservationGroup(user, NOW, NOW.plusSeconds(300));
    }

    // #89: 처리 안 되는 장기 미결이 batchSize 이상 쌓여도 그 뒤 결제가 다음 주기에 보정 대상이 된다.
    private static List<Long> ids(long fromInclusive, long toInclusive) {
        return java.util.stream.LongStream.rangeClosed(fromInclusive, toInclusive).boxed().toList();
    }

    @Test
    @DisplayName("#89 CONFIRMING: 앞 20건이 계속 미결이어도 21번째 건을 다음 주기에 보정하고, 끝까지 돌면 처음부터 다시 읽는다")
    void staleConfirmingBatchAdvancesPastStuckHead() {
        when(paymentRepository.findStaleConfirmingIds(any(), eq(0L), any())).thenReturn(ids(1, 20));
        when(paymentRepository.findStaleConfirmingIds(any(), eq(20L), any())).thenReturn(List.of(21L));

        service.reconcileStaleConfirmingPayments(Duration.ZERO, 20);
        verify(transactionService, never()).loadRecoverySnapshot(21L);

        service.reconcileStaleConfirmingPayments(Duration.ZERO, 20);
        verify(transactionService).loadRecoverySnapshot(21L);

        service.reconcileStaleConfirmingPayments(Duration.ZERO, 20);
        verify(paymentRepository, org.mockito.Mockito.times(2)).findStaleConfirmingIds(any(), eq(0L), any());
        verify(paymentRepository, org.mockito.Mockito.times(1)).findStaleConfirmingIds(any(), eq(20L), any());
    }

    @Test
    @DisplayName("#89 CANCELING: 앞 20건이 계속 미결이어도 21번째 건을 다음 주기에 보정하고, 끝까지 돌면 처음부터 다시 읽는다")
    void staleCancelingBatchAdvancesPastStuckHead() {
        when(paymentRepository.findStaleCancelingIds(any(), eq(0L), any())).thenReturn(ids(1, 20));
        when(paymentRepository.findStaleCancelingIds(any(), eq(20L), any())).thenReturn(List.of(21L));
        when(paymentCancelService.recoverCanceling(any())).thenReturn(CancelOutcome.KEEP_CANCELING);

        service.reconcileStaleCancelingPayments(Duration.ZERO, 20);
        verify(paymentCancelService, never()).recoverCanceling(21L);

        service.reconcileStaleCancelingPayments(Duration.ZERO, 20);
        verify(paymentCancelService).recoverCanceling(21L);

        service.reconcileStaleCancelingPayments(Duration.ZERO, 20);
        verify(paymentRepository, org.mockito.Mockito.times(2)).findStaleCancelingIds(any(), eq(0L), any());
        verify(paymentRepository, org.mockito.Mockito.times(1)).findStaleCancelingIds(any(), eq(20L), any());
    }

    @Test
    @DisplayName("#89 커서는 CONFIRMING 과 CANCELING 이 따로 움직인다")
    void cursorsAreIndependentPerStatus() {
        when(paymentRepository.findStaleConfirmingIds(any(), eq(0L), any())).thenReturn(ids(1, 20));
        when(paymentRepository.findStaleCancelingIds(any(), eq(0L), any())).thenReturn(List.of(5L));
        when(paymentCancelService.recoverCanceling(any())).thenReturn(CancelOutcome.KEEP_CANCELING);

        service.reconcileStaleConfirmingPayments(Duration.ZERO, 20);
        service.reconcileStaleCancelingPayments(Duration.ZERO, 20);

        verify(paymentRepository).findStaleCancelingIds(any(), eq(0L), any());
    }
}
