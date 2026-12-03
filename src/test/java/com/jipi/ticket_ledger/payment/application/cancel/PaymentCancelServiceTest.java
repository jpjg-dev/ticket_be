package com.jipi.ticket_ledger.payment.application.cancel;

import com.jipi.ticket_ledger.payment.application.observability.PaymentRecoveryMetrics;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.infrastructure.TossCancelResponse;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.infrastructure.TossPaymentLookupResponse;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayException;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentCancelServiceTest {

    private static final Long PAYMENT_ID = 1L;
    private static final Long OWNER_ID = 100L;

    @Mock
    private PaymentGateway paymentGateway;

    @Mock
    private PaymentCancelTransactionService paymentCancelTransactionService;

    @Mock
    private PaymentRecoveryMetrics paymentRecoveryMetrics;

    private PaymentCancelService paymentCancelService;

    @BeforeEach
    void setUp() {
        paymentCancelService = new PaymentCancelService(
                paymentGateway, paymentCancelTransactionService, paymentRecoveryMetrics);
    }

    private TossPaymentLookupResponse lookup(String paymentKey, String status, String currency) {
        return new TossPaymentLookupResponse(paymentKey, "order-1", status, "CARD", 11000, currency);
    }

    private CancelingPaymentSnapshot markedSnapshot() {
        return new CancelingPaymentSnapshot(PAYMENT_ID, "order-1", 10L, "pay-key-1", 11000, "KRW", OWNER_ID, false);
    }

    @Test
    @DisplayName("cancel: PG 취소 성공(CANCELED) 이면 멱등키로 호출하고 FINALIZE 를 적용한다")
    void cancelSuccessFinalize() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1"))
                .thenReturn(new TossCancelResponse("pay-key-1", "CANCELED", 11000, "KRW"));
        when(paymentCancelTransactionService.applyDecision(eq(PAYMENT_ID), any(CancelDecision.class), eq(PaymentEventSource.NORMAL)))
                .thenReturn(true);

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        assertEquals(PaymentStatus.CANCELED, result);
        verify(paymentGateway).cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1");
        verify(paymentCancelTransactionService).applyDecision(
                eq(PAYMENT_ID),
                any(CancelDecision.class),
                eq(PaymentEventSource.NORMAL)
        );
    }

    @Test
    @DisplayName("cancel: PG 부분 취소 잔액이 남으면 CANCEL_REVIEW 로 격리하고 내부 취소를 적용하지 않는다")
    void cancelPartialCanceledWithBalanceMovesToCancelReview() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1"))
                .thenReturn(new TossCancelResponse("pay-key-1", "PARTIAL_CANCELED", 11000, 5000, "KRW"));
        when(paymentCancelTransactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.REFUND_NOT_CONFIRMED))
                .thenReturn(true);

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        assertEquals(PaymentStatus.CANCEL_REVIEW, result);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        // 동기 경로는 메트릭을 기록하지 않는다(트레이드오프 8). review backlog gauge 가 관측한다.
        verifyNoInteractions(paymentRecoveryMetrics);
    }

    @Test
    @DisplayName("cancel: HOLD_MANUAL 인데 락 후 이미 CANCELING 이 아니면(경합) 결제의 실제 상태를 반환한다")
    void cancelHoldManualRaceReturnsActualStatus() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1"))
                .thenReturn(new TossCancelResponse("different-key", "CANCELED", 11000, "KRW"));
        when(paymentCancelTransactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.PG_RESPONSE_MISMATCH))
                .thenReturn(false);
        // 보정 스케줄러가 먼저 CANCEL_REVIEW 로 격리한 경합.
        when(paymentCancelTransactionService.findStatus(PAYMENT_ID)).thenReturn(PaymentStatus.CANCEL_REVIEW);

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        assertEquals(PaymentStatus.CANCEL_REVIEW, result);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
    }

    @Test
    @DisplayName("cancel: FINALIZE 인데 재락 후 이미 CANCELING 이 아니면(경합) CANCELED 로 단정하지 않고 실제 상태를 반환한다")
    void cancelFinalizeRaceReturnsActualStatus() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1"))
                .thenReturn(new TossCancelResponse("pay-key-1", "CANCELED", 11000, "KRW"));
        when(paymentCancelTransactionService.applyDecision(eq(PAYMENT_ID), any(CancelDecision.class), eq(PaymentEventSource.NORMAL)))
                .thenReturn(false);
        when(paymentCancelTransactionService.findStatus(PAYMENT_ID)).thenReturn(PaymentStatus.CANCEL_REVIEW);

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        assertEquals(PaymentStatus.CANCEL_REVIEW, result);
    }

    @Test
    @DisplayName("cancel: PG 취소 호출 실패 + 조회 결과 CANCELED 이면 FINALIZE 를 적용한다")
    void cancelFailThenLookupCanceledFinalize() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1"))
                .thenThrow(new PaymentGatewayException("boom"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(new TossPaymentLookupResponse("pay-key-1", "order-1", "CANCELED", "CARD", 11000, "KRW"));
        when(paymentCancelTransactionService.applyDecision(eq(PAYMENT_ID), any(CancelDecision.class), eq(PaymentEventSource.NORMAL)))
                .thenReturn(true);

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        assertEquals(PaymentStatus.CANCELED, result);
        verify(paymentCancelTransactionService).applyDecision(
                eq(PAYMENT_ID),
                any(CancelDecision.class),
                eq(PaymentEventSource.NORMAL)
        );
        // 실제 전이(true)로 확정한 것이므로 경합 재조회를 하지 않는다.
        verify(paymentCancelTransactionService, never()).findStatus(any());
        verifyNoInteractions(paymentRecoveryMetrics);
    }

    @Test
    @DisplayName("cancel: PG 취소 호출 실패 + 조회 결과 DONE(아직 취소 안 먹음) 이면 CANCELING 유지, 무쓰기")
    void cancelFailThenLookupDoneKeepsCanceling() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1"))
                .thenThrow(new PaymentGatewayException("boom"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(new TossPaymentLookupResponse("pay-key-1", "order-1", "DONE", "CARD", 11000, "KRW"));

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        // KEEP_CANCELING: 미확정을 "취소 완료"로 응답하지 않는다.
        assertEquals(PaymentStatus.CANCELING, result);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        verify(paymentCancelTransactionService, never()).holdForReview(any(), any());
        verify(paymentCancelTransactionService, never()).findStatus(any());
        verifyNoInteractions(paymentRecoveryMetrics);
    }

    @Test
    @DisplayName("cancel: PG 취소 timeout + 조회까지 실패면 CANCELING 유지, 예외를 삼킨다")
    void cancelTimeoutAndLookupFailKeepsCanceling() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.cancel("pay-key-1", "사용자 요청", "KRW", "cancel:1"))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenThrow(new PaymentGatewayException("timeout"));

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        // CANCEL_UNRESOLVED: 결과를 모르므로 CANCELING 으로 응답한다.
        assertEquals(PaymentStatus.CANCELING, result);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        verify(paymentCancelTransactionService, never()).holdForReview(any(), any());
        verify(paymentCancelTransactionService, never()).findStatus(any());
        verifyNoInteractions(paymentRecoveryMetrics);
    }

    @Test
    @DisplayName("cancel: markCanceling 이 이미 CANCELED(멱등)면 외부 호출 없이 즉시 종료한다")
    void cancelAlreadyCanceledIdempotent() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, OWNER_ID))
                .thenReturn(CancelingPaymentSnapshot.alreadyCanceled(PAYMENT_ID, "order-1", 10L));

        PaymentStatus result = paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", OWNER_ID);

        assertEquals(PaymentStatus.CANCELED, result);
        verifyNoInteractions(paymentGateway);
        verify(paymentCancelTransactionService, never()).findStatus(any());
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
    }

    @Test
    @DisplayName("cancel: 소유자 검증 실패로 markCanceling 이 예외를 던지면 외부 호출/적용 없이 전파한다")
    void cancelForbiddenPropagates() {
        when(paymentCancelTransactionService.markCanceling(PAYMENT_ID, 999L))
                .thenThrow(new IllegalStateException("잘못된 접근 입니다."));

        assertThrows(IllegalStateException.class,
                () -> paymentCancelService.cancel(PAYMENT_ID, "사용자 요청", 999L));

        verifyNoInteractions(paymentGateway);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
    }

    @Test
    @DisplayName("recoverCanceling: 조회 결과 CANCELED 면 재취소 없이 FINALIZE 를 적용한다")
    void recoverCancelingLookupCanceledFinalize() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(lookup("pay-key-1", "CANCELED", "KRW"));
        when(paymentCancelTransactionService.applyDecision(eq(PAYMENT_ID), any(CancelDecision.class), eq(PaymentEventSource.RECOVERY)))
                .thenReturn(true);

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.CANCELED, outcome);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(paymentCancelTransactionService).applyDecision(
                eq(PAYMENT_ID),
                any(CancelDecision.class),
                eq(PaymentEventSource.RECOVERY)
        );
        verify(paymentRecoveryMetrics).record(CancelOutcome.CANCELED);
    }

    @Test
    @DisplayName("recoverCanceling: 조회 DONE 이면 같은 멱등키로 재취소하고 성공(CANCELED)이면 FINALIZE 를 적용한다")
    void recoverCancelingLookupDoneReCancelFinalize() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(lookup("pay-key-1", "DONE", "KRW"));
        when(paymentGateway.cancel("pay-key-1", "CANCEL_RECOVERY", "KRW", "cancel:1"))
                .thenReturn(new TossCancelResponse("pay-key-1", "CANCELED", 11000, "KRW"));
        when(paymentCancelTransactionService.applyDecision(eq(PAYMENT_ID), any(CancelDecision.class), eq(PaymentEventSource.RECOVERY)))
                .thenReturn(true);

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.CANCELED, outcome);
        verify(paymentGateway).cancel("pay-key-1", "CANCEL_RECOVERY", "KRW", "cancel:1");
        verify(paymentCancelTransactionService).applyDecision(
                eq(PAYMENT_ID),
                any(CancelDecision.class),
                eq(PaymentEventSource.RECOVERY)
        );
        verify(paymentRecoveryMetrics).record(CancelOutcome.CANCELED);
    }

    @Test
    @DisplayName("recoverCanceling: 조회 DONE → 재취소 후에도 여전히 DONE 이면 CANCELING 유지, 무쓰기(KEEP_CANCELING)")
    void recoverCancelingReCancelStillDoneKeepsCanceling() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(lookup("pay-key-1", "DONE", "KRW"));
        when(paymentGateway.cancel("pay-key-1", "CANCEL_RECOVERY", "KRW", "cancel:1"))
                .thenReturn(new TossCancelResponse("pay-key-1", "DONE", 11000, "KRW"));

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.KEEP_CANCELING, outcome);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        verify(paymentRecoveryMetrics).record(CancelOutcome.KEEP_CANCELING);
    }

    @Test
    @DisplayName("recoverCanceling: 재취소 호출 실패 + 폴백 조회도 실패면 무쓰기 CANCELING 유지(CANCEL_UNRESOLVED)")
    void recoverCancelingReCancelFailsAndLookupFailsKeepsCanceling() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(lookup("pay-key-1", "DONE", "KRW"))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.cancel("pay-key-1", "CANCEL_RECOVERY", "KRW", "cancel:1"))
                .thenThrow(new PaymentGatewayException("timeout"));

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.CANCEL_UNRESOLVED, outcome);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        verify(paymentRecoveryMetrics).record(CancelOutcome.CANCEL_UNRESOLVED);
    }

    @Test
    @DisplayName("recoverCanceling: 조회 paymentKey 불일치면 재취소/적용 없이 CANCEL_REVIEW 로 격리하고 held_manual 1회 기록")
    void recoverCancelingPaymentKeyMismatchHoldManual() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(lookup("different-pay-key", "DONE", "KRW"));
        when(paymentCancelTransactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.PG_RESPONSE_MISMATCH))
                .thenReturn(true);

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.HELD_MANUAL, outcome);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        verify(paymentCancelTransactionService).holdForReview(PAYMENT_ID, PaymentReviewReason.PG_RESPONSE_MISMATCH);
        verify(paymentRecoveryMetrics).record(CancelOutcome.HELD_MANUAL);
    }

    @Test
    @DisplayName("recoverCanceling: HOLD_MANUAL 인데 락 후 이미 CANCELING 이 아니면 NOOP, held_manual 미기록")
    void recoverCancelingHoldManualRaceIsNoop() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenReturn(lookup("pay-key-1", "IN_PROGRESS", "KRW"));
        when(paymentCancelTransactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.UNKNOWN_PG_STATUS))
                .thenReturn(false);

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.NOOP_NOT_CANCELING, outcome);
        verify(paymentRecoveryMetrics).record(CancelOutcome.NOOP_NOT_CANCELING);
        verify(paymentRecoveryMetrics, never()).record(CancelOutcome.HELD_MANUAL);
    }

    @Test
    @DisplayName("recoverCanceling: 조회가 RestClientException 이면 무쓰기 CANCELING 유지(LOOKUP_UNRESOLVED)")
    void recoverCancelingLookupFailsKeepsCanceling() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(markedSnapshot());
        when(paymentGateway.getPaymentByPaymentKey("pay-key-1"))
                .thenThrow(new PaymentGatewayException("timeout"));

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.LOOKUP_UNRESOLVED, outcome);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        verify(paymentRecoveryMetrics).record(CancelOutcome.LOOKUP_UNRESOLVED);
    }

    @Test
    @DisplayName("recoverCanceling: 스냅샷이 null(이미 해소)이면 아무것도 하지 않는다(NOOP)")
    void recoverCancelingSnapshotNullNoop() {
        when(paymentCancelTransactionService.loadCancelingSnapshot(PAYMENT_ID)).thenReturn(null);

        CancelOutcome outcome = paymentCancelService.recoverCanceling(PAYMENT_ID);

        assertEquals(CancelOutcome.NOOP_NOT_CANCELING, outcome);
        verifyNoInteractions(paymentGateway);
        verify(paymentCancelTransactionService, never()).applyDecision(any(), any(), any());
        verify(paymentRecoveryMetrics).record(CancelOutcome.NOOP_NOT_CANCELING);
    }
}
