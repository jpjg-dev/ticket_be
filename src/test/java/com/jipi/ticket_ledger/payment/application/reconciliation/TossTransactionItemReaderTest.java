package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction;
import com.jipi.ticket_ledger.payment.infrastructure.TossTransactionResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.batch.item.ExecutionContext;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Toss 거래 페이지 읽기와 재시작 커서(#101).
class TossTransactionItemReaderTest {

    private static final LocalDate TARGET = LocalDate.parse("2026-12-05");
    private static final LocalDateTime START = LocalDateTime.parse("2026-12-05T00:00:00");
    private static final LocalDateTime END = LocalDateTime.parse("2026-12-05T23:59:59");
    private static final int PAGE = 2;

    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private final ReconciliationWindow window = ReconciliationWindow.of(TARGET, ZoneId.of("Asia/Seoul"));

    @Test
    @DisplayName("대상일 KST 하루(00:00:00~23:59:59)를 limit 단위로 읽고, 다음 페이지는 앞 페이지 마지막 transactionKey 다음부터, 덜 찬 페이지에서 끝난다")
    void readsPagesUntilShortPage() {
        when(gateway.getTransactions(START, END, null, PAGE)).thenReturn(List.of(tx("t1"), tx("t2")));
        when(gateway.getTransactions(START, END, "t2", PAGE)).thenReturn(List.of(tx("t3"), tx("t4")));
        when(gateway.getTransactions(START, END, "t4", PAGE)).thenReturn(List.of(tx("t5")));
        TossTransactionItemReader reader = new TossTransactionItemReader(gateway, window, PAGE);
        reader.open(new ExecutionContext());

        assertEquals(List.of("t1", "t2", "t3", "t4", "t5"), readAll(reader));
        verify(gateway, never()).getTransactions(eq(START), eq(END), eq("t5"), eq(PAGE));
    }

    @Test
    @DisplayName("마지막 페이지가 정확히 limit 개로 끝나면 빈 다음 페이지를 한 번 더 확인하고 끝난다")
    void fullLastPageIsFollowedByEmptyPage() {
        when(gateway.getTransactions(START, END, null, PAGE)).thenReturn(List.of(tx("t1"), tx("t2")));
        when(gateway.getTransactions(START, END, "t2", PAGE)).thenReturn(List.of());
        TossTransactionItemReader reader = new TossTransactionItemReader(gateway, window, PAGE);
        reader.open(new ExecutionContext());

        assertEquals(List.of("t1", "t2"), readAll(reader));
    }

    @Test
    @DisplayName("chunk 커밋 시 마지막으로 넘긴 거래 키를 ExecutionContext 에 저장한다")
    void updateStoresLastReadKey() {
        when(gateway.getTransactions(START, END, null, PAGE)).thenReturn(List.of(tx("t1"), tx("t2")));
        TossTransactionItemReader reader = new TossTransactionItemReader(gateway, window, PAGE);
        ExecutionContext context = new ExecutionContext();
        reader.open(context);

        reader.read();
        reader.update(context);

        assertEquals("t1", context.getString(TossTransactionItemReader.CURSOR_KEY));
    }

    @Test
    @DisplayName("재시작: 저장된 커서 다음부터 읽고 처음부터 다시 읽지 않는다")
    void restartResumesFromSavedCursor() {
        when(gateway.getTransactions(START, END, "t3", PAGE)).thenReturn(List.of(tx("t4")));
        ExecutionContext saved = new ExecutionContext();
        saved.putString(TossTransactionItemReader.CURSOR_KEY, "t3");
        TossTransactionItemReader reader = new TossTransactionItemReader(gateway, window, PAGE);
        reader.open(saved);

        assertEquals(List.of("t4"), readAll(reader));
        verify(gateway, never()).getTransactions(eq(START), eq(END), isNull(), eq(PAGE));
    }

    private static List<String> readAll(TossTransactionItemReader reader) {
        List<String> keys = new ArrayList<>();
        PaymentGatewayTransaction next;
        while ((next = reader.read()) != null) {
            keys.add(next.transactionKey());
        }
        assertNull(reader.read());
        return keys;
    }

    private static TossTransactionResponse tx(String key) {
        return new TossTransactionResponse(key, "pk-" + key, "order-" + key, "카드", "DONE",
                "2026-12-05T12:00:00+09:00", "KRW", 11_000L);
    }
}
