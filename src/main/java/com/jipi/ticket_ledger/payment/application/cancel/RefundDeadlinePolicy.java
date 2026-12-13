package com.jipi.ticket_ledger.payment.application.cancel;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 사용자 환불 마감 규칙(#107): 공연 시작 N분 전부터(정확히 N분 전 포함) 새 취소를 받지 않는다.
 * 사용자가 새로 시작하는 취소(APPROVED -> CANCELING)에만 쓴다. 이미 시작한 취소의 재진입·보정과
 * 승인 보정의 환불, 관리자 종결은 돈을 맞추는 일이라 마감과 무관하다.
 */
@Component
public class RefundDeadlinePolicy {

    private final Duration cutoffBeforeStart;
    private final ZoneId serviceZone;

    public RefundDeadlinePolicy(@Value("${payment.cancel.refund-cutoff-before-start}") Duration cutoffBeforeStart,
                                @Value("${app.time.service-zone}") String serviceZone) {
        if (cutoffBeforeStart.isNegative()) {
            throw new IllegalArgumentException("payment.cancel.refund-cutoff-before-start는 0 이상이어야 합니다.");
        }
        this.cutoffBeforeStart = cutoffBeforeStart;
        this.serviceZone = ZoneId.of(serviceZone);
    }

    /** 공연 시각은 서비스 타임존의 벽시계 값이라 그 존으로 해석해 비교한다. */
    boolean isClosed(LocalDateTime showStartAt, Instant now) {
        Instant deadline = showStartAt.atZone(serviceZone).toInstant().minus(cutoffBeforeStart);
        return !now.isBefore(deadline);
    }

    String rejectionMessage() {
        return "공연 시작 %d분 전부터는 환불할 수 없습니다.".formatted(cutoffBeforeStart.toMinutes());
    }
}
