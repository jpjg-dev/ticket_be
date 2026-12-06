package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationItemRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.core.StepContribution;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.repeat.RepeatStatus;

import java.time.Clock;

/**
 * "우리에만 있음"을 찾는 두 번째 Step(#101).
 * <p>
 * <b>Tasklet</b> 은 chunk(읽기-처리-쓰기 반복) 없이 한 번 실행되는 Step 이다. 여기서는 DB 안에서 끝나는 INSERT ... SELECT
 * 두 번이라 Toss 호출이 없고, Step 트랜잭션(일반 JPA 트랜잭션) 하나로 짧게 끝난다.
 * 앞 Step 이 그날 Toss 거래 결과를 모두 남긴 뒤여야 "그날 PG 기록에 없음"을 판정할 수 있다.
 */
@Slf4j
public class OursOnlyReconciliationTasklet implements Tasklet {

    private final PaymentReconciliationItemRepository itemRepository;
    private final ReconciliationWindow window;
    private final Clock clock;

    public OursOnlyReconciliationTasklet(PaymentReconciliationItemRepository itemRepository,
                                         ReconciliationWindow window, Clock clock) {
        this.itemRepository = itemRepository;
        this.window = window;
        this.clock = clock;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
        int approvals = itemRepository.insertOursOnlyApprovals(window.targetDate(), window.from(), window.to(), clock.instant());
        int cancels = itemRepository.insertOursOnlyCancels(window.targetDate(), window.from(), window.to(), clock.instant());
        if (approvals + cancels > 0) {
            log.warn("event={} targetDate={} result=OURS_ONLY approvals={} cancels={}",
                    LogEvents.PAYMENT_RECONCILIATION_MISMATCH, window.targetDate(), approvals, cancels);
        }
        return RepeatStatus.FINISHED;
    }
}
