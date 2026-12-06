package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction;
import org.springframework.batch.item.ExecutionContext;
import org.springframework.batch.item.ItemStreamReader;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * Toss 거래를 페이지 단위로 읽는 Reader(#101).
 * <p>
 * <b>ItemReader</b>: Step 이 read() 를 반복 호출해 한 건씩 받는다. null 을 돌려주면 "더 없음"이라 Step 이 끝난다.
 * <b>ItemStream</b>(open/update/close): 재시작을 위한 훅이다. Step 은 chunk 를 커밋할 때마다 update() 를 불러
 * 지금까지 읽은 위치를 <b>ExecutionContext</b>(Step 실행에 딸린 키-값 저장소, 메타 테이블에 저장)에 넣는다.
 * Job 이 중간에 실패해 같은 파라미터로 다시 실행되면 open() 에서 그 위치를 꺼내 이어 읽는다.
 * <p>
 * 커서는 Toss 의 startingAfter(마지막으로 넘긴 거래의 transactionKey)다. 마지막 페이지 판정은 문서에 명시가 없어
 * "받은 건수 &lt; limit 이면 끝"으로 본다(빈 배열이 와도 끝).
 * <p>
 * 이 Reader 는 DB 를 쓰지 않는다. Step 의 chunk 트랜잭션을 DB 없는 트랜잭션 매니저로 두어,
 * Toss 호출(최대 60초) 동안 DB 커넥션·트랜잭션을 잡지 않게 했다(트랜잭션 안 외부 PG 호출 금지 규칙).
 */
public class TossTransactionItemReader implements ItemStreamReader<PaymentGatewayTransaction> {

    static final String CURSOR_KEY = "tossTransactions.startingAfter";

    private final PaymentGateway paymentGateway;
    private final ReconciliationWindow window;
    private final int pageSize;

    private final Deque<PaymentGatewayTransaction> buffer = new ArrayDeque<>();
    private String lastReadKey;
    private boolean lastPageFetched;

    public TossTransactionItemReader(PaymentGateway paymentGateway, ReconciliationWindow window, int pageSize) {
        this.paymentGateway = paymentGateway;
        this.window = window;
        this.pageSize = pageSize;
    }

    @Override
    public void open(ExecutionContext executionContext) {
        // 재시작이면 직전 실행이 마지막으로 커밋한 위치부터, 처음이면 처음부터.
        lastReadKey = executionContext.containsKey(CURSOR_KEY) ? executionContext.getString(CURSOR_KEY) : null;
    }

    @Override
    public PaymentGatewayTransaction read() {
        if (buffer.isEmpty()) {
            if (lastPageFetched) {
                return null;
            }
            List<PaymentGatewayTransaction> page =
                    paymentGateway.getTransactions(window.pgStart(), window.pgEnd(), lastReadKey, pageSize);
            buffer.addAll(page);
            lastPageFetched = page.size() < pageSize;
            if (buffer.isEmpty()) {
                return null;
            }
        }
        PaymentGatewayTransaction next = buffer.poll();
        lastReadKey = next.transactionKey();
        return next;
    }

    @Override
    public void update(ExecutionContext executionContext) {
        // chunk 커밋 시점: 지금까지 read() 로 넘긴 거래는 모두 Writer 가 처리했으므로 그 다음부터가 재시작 위치다.
        if (lastReadKey != null) {
            executionContext.putString(CURSOR_KEY, lastReadKey);
        }
    }
}
