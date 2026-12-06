package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationItemRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationResult;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.ItemWriter;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * chunk(거래 묶음)를 우리 결제와 비교해 결과를 남기는 Writer(#101).
 * <p>
 * chunk 지향 처리에서 Writer 는 Reader 가 모은 N건을 한 번에 받는다. 이 Step 의 chunk 트랜잭션은 DB 가 없는
 * 트랜잭션이라(Reader 의 Toss 호출 때문에), DB 작업은 여기서 {@link TransactionTemplate} 으로 짧게 따로 연다.
 * 그래서 "주문 조회 + 결과 INSERT"만 한 트랜잭션에 들고, 외부 호출은 그 안에 없다.
 * 결과는 판정만 남긴다 — 결제 상태 변경·환불 같은 자동 보정은 하지 않는다.
 */
@Slf4j
public class TransactionReconciliationWriter implements ItemWriter<PaymentGatewayTransaction> {

    private final PaymentRepository paymentRepository;
    private final PaymentReconciliationItemRepository itemRepository;
    private final TransactionTemplate transactionTemplate;
    private final ReconciliationWindow window;
    private final Clock clock;

    public TransactionReconciliationWriter(PaymentRepository paymentRepository,
                                           PaymentReconciliationItemRepository itemRepository,
                                           TransactionTemplate transactionTemplate,
                                           ReconciliationWindow window,
                                           Clock clock) {
        this.paymentRepository = paymentRepository;
        this.itemRepository = itemRepository;
        this.transactionTemplate = transactionTemplate;
        this.window = window;
        this.clock = clock;
    }

    @Override
    public void write(Chunk<? extends PaymentGatewayTransaction> chunk) {
        transactionTemplate.executeWithoutResult(status -> {
            Map<String, Payment> paymentsByOrderId = paymentRepository.findAllByOrderIdIn(
                            chunk.getItems().stream().map(PaymentGatewayTransaction::orderId).distinct().toList())
                    .stream()
                    .collect(Collectors.toMap(Payment::getOrderId, Function.identity()));
            Instant now = clock.instant();
            for (PaymentGatewayTransaction transaction : chunk) {
                record(transaction, paymentsByOrderId.get(transaction.orderId()), now);
            }
        });
    }

    private void record(PaymentGatewayTransaction transaction, Payment payment, Instant now) {
        PaymentReconciliationRule.Decision decision = PaymentReconciliationRule.decide(transaction, payment);
        itemRepository.insertIfAbsent(
                window.targetDate(),
                transaction.transactionKey(),
                payment == null ? null : payment.getId(),
                transaction.orderId(),
                transaction.paymentKey(),
                transaction.status(),
                transaction.amount(),
                payment == null ? null : payment.getStatus().name(),
                payment == null ? null : payment.totalAmountWithVat(),
                decision.result().name(),
                decision.reason(),
                now
        );
        if (decision.result() != PaymentReconciliationResult.MATCHED) {
            log.warn("event={} targetDate={} orderId={} transactionKey={} result={} reason={} pgStatus={} ourStatus={}",
                    LogEvents.PAYMENT_RECONCILIATION_MISMATCH, window.targetDate(), transaction.orderId(),
                    transaction.transactionKey(), decision.result(), decision.reason(), transaction.status(),
                    payment == null ? "N/A" : payment.getStatus());
        }
    }
}
