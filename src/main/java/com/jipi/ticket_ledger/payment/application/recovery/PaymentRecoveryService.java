package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.payment.application.cancel.PaymentCancelService;
import com.jipi.ticket_ledger.payment.application.observability.PaymentRecoveryMetrics;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayCircuitState;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayException;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPayment;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPaymentNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.Optional;
import java.util.function.Predicate;

@Service
@RequiredArgsConstructor
@Slf4j
// 보정 스케줄러 설정을 여기서 등록한다. 스케줄링 on/off 와 무관하게 바인딩·검증되도록(누락 시 기동 실패) 조건 없는 빈에 둔다.
@EnableConfigurationProperties(PaymentRecoverySchedulerProperties.class)
public class PaymentRecoveryService {

    private final PaymentRepository paymentRepository;
    private final PaymentGateway paymentGateway;
    private final PaymentGatewayCircuitState paymentGatewayCircuitState;
    private final PaymentRecoveryTransactionService paymentRecoveryTransactionService;
    private final PaymentCancelService paymentCancelService;
    private final PaymentRecoveryMetrics paymentRecoveryMetrics;
    private final PaymentRecoverySchedulerProperties properties;
    private final Clock clock;

    // #89: 매 주기 앞 batchSize 건만 읽으면 PG 에서 계속 미결인 건이 batchSize 이상 쌓일 때 그 뒤 결제가 영원히 대상에
    // 들지 못한다. 직전 배치의 마지막 id 다음부터 이어 읽고(id > cursor), 배치가 batchSize 보다 적게 차면(끝까지 돎)
    // 다음 주기는 처음부터 읽는다. 단일 인스턴스 전제의 프로세스 메모리 커서다(재기동하면 처음부터, 다중 인스턴스는 #38).
    private final AtomicLong confirmingCursor = new AtomicLong();
    private final AtomicLong cancelingCursor = new AtomicLong();

    /**
     * CONFIRMING 회색지대 보정 1회. 배치·동기 경로가 공유한다.
     * (1) readonly 스냅샷 → (외부) PG 조회 → (2) 순수 결정 → (3) 필요 시 환불(락 밖) → (4) 락 하 적용 → metric.
     * <p>
     * PG 조회/환불의 RestClientException 은 내부에서 흡수해 CONFIRMING 을 유지하고(LOOKUP_UNRESOLVED/REFUND_PENDING)
     * 다음 주기에 재시도한다. 그 외 예외는 호출자(배치 격리/동기 전파)로 전파한다.
     */
    RecoveryOutcome recover(Long paymentId) {
        return recover(paymentId, false);
    }

    /**
     * @param confirmRejectedAsNotFound 방금 승인 API 가 저장된 결제키를 "존재하지 않는 결제"로 거절했는가(동기 경로만 true 가능)
     */
    private RecoveryOutcome recover(Long paymentId, boolean confirmRejectedAsNotFound) {
        RecoverySnapshot snapshot = paymentRecoveryTransactionService.loadRecoverySnapshot(paymentId);
        if (snapshot == null) {
            return record(RecoveryOutcome.NOOP_NOT_CONFIRMING);
        }

        PaymentGatewayPayment lookup;
        try {
            // 승인 요청에 쓴 키로 조회한다. 키가 없는 기존 행만 orderId 로 조회한다(#105).
            lookup = snapshot.requestedPaymentKey() == null
                    ? paymentGateway.getPaymentByOrderId(snapshot.orderId())
                    : paymentGateway.getPaymentByPaymentKey(snapshot.requestedPaymentKey());
        } catch (PaymentGatewayPaymentNotFoundException e) {
            if (RecoveryPolicy.canFailAsNotFound(
                    snapshot, confirmRejectedAsNotFound, clock.instant(), properties.paymentNotFoundFailAfter())) {
                return record(paymentRecoveryTransactionService.applyDecision(paymentId, RecoveryDecision.fail(), null));
            }
            log.warn("PG has no such payment but approval may still be in flight, leaving CONFIRMING. paymentId={} orderId={}",
                    paymentId, snapshot.orderId());
            return record(RecoveryOutcome.LOOKUP_UNRESOLVED);
        } catch (PaymentGatewayException e) {
            // 조회 실패 로그는 PG 어댑터가 남긴다. 여기선 다음 주기 위임 결정만 남긴다.
            log.warn("Recovery lookup failed, leaving CONFIRMING for next cycle. paymentId={} orderId={}",
                    paymentId, snapshot.orderId());
            return record(RecoveryOutcome.LOOKUP_UNRESOLVED);
        }

        RecoveryDecision decision = RecoveryPolicy.decide(snapshot, lookup);

        if (RecoveryPolicy.isAnotherOrdersPayment(snapshot, lookup)) {
            log.warn("Requested payment key belongs to another order, failing only our payment. paymentId={} ourOrderId={} pgOrderId={} pgStatus={}",
                    paymentId, snapshot.orderId(), lookup.orderId(), lookup.status());
        }

        if (decision.action() == RecoveryAction.RETRY_LATER) {
            log.info("PG payment is still processing, leaving CONFIRMING for next cycle. paymentId={} orderId={} pgStatus={}",
                    paymentId, snapshot.orderId(), lookup.status());
            return record(RecoveryOutcome.PG_PROCESSING);
        }

        if (decision.action() == RecoveryAction.HOLD_MANUAL) {
            // 주문 불일치나 알 수 없는 PG 상태는 자동 변경하지 않고 CONFIRM_REVIEW 로 격리해 자동 보정 루프에서 뺀다.
            // held_manual 은 실제 전이가 일어난 1회만 기록한다(경합으로 이미 해소됐으면 NOOP).
            // 여기선 판단 근거(PG 응답)만 남기고, 격리 전이 error 로그는 holdForReview 가 전이 시에만 남긴다.
            log.warn("CONFIRMING payment HOLD_MANUAL decided. paymentId={} ourOrderId={} pgOrderId={} pgStatus={} reviewReason={}",
                    paymentId, snapshot.orderId(), lookup.orderId(), lookup.status(), decision.reviewReason());
            boolean held = paymentRecoveryTransactionService.holdForReview(paymentId, decision.reviewReason());
            return record(held ? RecoveryOutcome.HELD_MANUAL : RecoveryOutcome.NOOP_NOT_CONFIRMING);
        }

        if (decision.action() == RecoveryAction.REFUND_THEN_FAIL) {
            try {
                paymentGateway.cancel(
                        lookup.paymentKey(),
                        decision.refundReason(),
                        snapshot.currency(),
                        Payment.cancelIdempotencyKey(paymentId)
                );
            } catch (PaymentGatewayException e) {
                // 취소(환불) 호출 실패 로그는 PG 어댑터가 남긴다. CONFIRMING 유지 → 다음 주기 재시도.
                log.error("Refund failed for CONFIRMING payment, will retry next cycle. paymentId={} orderId={}",
                        paymentId, snapshot.orderId());
                return record(RecoveryOutcome.REFUND_PENDING);
            }
        }

        return record(paymentRecoveryTransactionService.applyDecision(paymentId, decision, lookup));
    }

    private RecoveryOutcome record(RecoveryOutcome outcome) {
        paymentRecoveryMetrics.record(outcome);
        return outcome;
    }

    /**
     * 컨트롤러 confirm 실패 시 호출하는 단건 동기 재조회.
     * 결제가 CONFIRMING 회색지대일 때만 스케줄러와 동일한 보정 로직을 즉시 1회 적용한다.
     * PG가 여전히 응답하지 않으면 CONFIRMING으로 두고 보정 스케줄러에 위임한다.
     *
     * @param confirmRejectedAsNotFound 승인 API 가 이 결제의 키를 "존재하지 않는 결제"로 거절했는가
     * @return handled=true 이면 CONFIRMING 회색지대를 처리한 것(현재 상태를 그대로 응답해도 됨),
     *         handled=false 이면 confirm 진입 전 정상 비즈니스 거절이므로 호출 측에서 원래 예외를 전파해야 한다.
     */
    public SyncReconcileResult reconcileConfirmingPaymentByOrderId(String orderId, boolean confirmRejectedAsNotFound) {
        Payment payment = paymentRepository.findByOrderId(orderId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.CONFIRMING) {
            return new SyncReconcileResult(payment == null ? null : payment.getId(), false);
        }

        // 조회/환불 RestClientException 은 recover 내부에서 흡수(CONFIRMING 유지)하므로 여기서 잡을 필요가 없다.
        // 그 외 예외만 전파된다(기존 동기 시맨틱 보존).
        recover(payment.getId(), confirmRejectedAsNotFound);

        Payment resolved = paymentRepository.findByOrderId(orderId).orElse(payment);
        return new SyncReconcileResult(resolved.getId(), true);
    }

    public record SyncReconcileResult(Long paymentId, boolean handled) {
    }

    @Transactional(readOnly = true)
    public List<Long> findStaleConfirmingPaymentIds(Duration grace, int batchSize) {
        Instant threshold = clock.instant().minus(grace);
        return nextBatch(confirmingCursor, batchSize,
                afterId -> paymentRepository.findStaleConfirmingIds(threshold, afterId, PageRequest.of(0, batchSize)));
    }

    @Transactional(readOnly = true)
    public List<Long> findStaleCancelingPaymentIds(Duration grace, int batchSize) {
        Instant threshold = clock.instant().minus(grace);
        return nextBatch(cancelingCursor, batchSize,
                afterId -> paymentRepository.findStaleCancelingIds(threshold, afterId, PageRequest.of(0, batchSize)));
    }

    private static List<Long> nextBatch(AtomicLong cursor, int batchSize, LongFunction<List<Long>> query) {
        List<Long> ids = query.apply(cursor.get());
        cursor.set(ids.size() < batchSize ? 0L : ids.getLast());
        return ids;
    }

    public int reconcileStaleConfirmingPayments(Duration grace, int batchSize) {
        return runRecoveryBatch("confirm", findStaleConfirmingPaymentIds(grace, batchSize),
                paymentId -> recover(paymentId).isRecovered());
    }

    public int reconcileStaleCancelingPayments(Duration grace, int batchSize) {
        return runRecoveryBatch("cancel", findStaleCancelingPaymentIds(grace, batchSize),
                paymentId -> paymentCancelService.recoverCanceling(paymentId).isRecovered());
    }

    /** 스케줄러 주기마다 CONFIRMING/CANCELING 잔량과 CONFIRM_REVIEW/CANCEL_REVIEW 수동 확인 대기 건수를 세어 backlog gauge 를 갱신한다(스크레이프마다 DB 조회 회피). */
    public void updateBacklogGauges() {
        long confirming = paymentRepository.countByStatus(PaymentStatus.CONFIRMING);
        long canceling = paymentRepository.countByStatus(PaymentStatus.CANCELING);
        paymentRecoveryMetrics.updateBacklog(confirming, canceling);
        paymentRecoveryMetrics.updateReviewBacklog(
                paymentRepository.countByStatus(PaymentStatus.CONFIRM_REVIEW),
                paymentRepository.countByStatus(PaymentStatus.CANCEL_REVIEW));

        Instant now = clock.instant();
        paymentRecoveryMetrics.updateOldestAge(
                ageSeconds(paymentRepository.findOldestConfirmingAt(), now),
                ageSeconds(paymentRepository.findOldestCancelingAt(), now));
    }

    private static long ageSeconds(Optional<Instant> oldest, Instant now) {
        return oldest.map(enteredAt -> Math.max(0L, Duration.between(enteredAt, now).getSeconds())).orElse(0L);
    }

    /**
     * 회색지대 보정 배치 공용 루프. (id 리스트, per-item 보정 함수) → per-item 예외격리 + recovered 집계.
     * 한 건의 실패(예상 못 한 오류 등)가 배치 전체를 멈추지 않도록 건별로 감싸고, 실패 건은 다음 주기에 재시도된다.
     * confirm/cancel 두 배치가 공유한다(제네릭 프레임워크가 아니라 private 메서드 하나).
     *
     * @param recoverFn per-item 보정 함수, 반환값은 터미널 수렴 여부(recoveredCount 집계용)
     */
    private int runRecoveryBatch(String operation, List<Long> paymentIds, Predicate<Long> recoverFn) {
        int recoveredCount = 0;
        int failedCount = 0;
        int processedCount = 0;
        for (Long paymentId : paymentIds) {
            if (paymentGatewayCircuitState.isLookupCircuitOpen()) {
                log.debug("Stopping {} gray-zone recovery batch because PG lookup circuit opened. remainingCount={}",
                        operation, paymentIds.size() - processedCount);
                break;
            }
            processedCount++;
            try {
                if (recoverFn.test(paymentId)) {
                    recoveredCount++;
                }
            } catch (Exception e) {
                failedCount++;
                paymentRecoveryMetrics.recordBatchException(operation);
                // 실패 건은 회색지대로 남아 다음 주기에 재시도되며, 매번 노출되도록 크게 로깅한다.
                log.error("Failed to reconcile {} gray-zone payment, skipping to next. paymentId={}", operation, paymentId, e);
            }
        }
        if (!paymentIds.isEmpty()) {
            log.info("Reconcile {} gray-zone payment batch finished. candidateCount={} recoveredCount={} failedCount={}",
                    operation, paymentIds.size(), recoveredCount, failedCount);
        }
        return recoveredCount;
    }
}
