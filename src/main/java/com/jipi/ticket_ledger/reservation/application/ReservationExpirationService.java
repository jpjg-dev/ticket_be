package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.reservation.domain.ReservationGroupRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReservationExpirationService {

    private final ReservationGroupRepository reservationGroupRepository;
    private final ReservationExpirationTransactionService transactionService;
    private final ReservationExpirationMetrics metrics;
    private final Clock clock;

    @Value("${reservation.expire-scheduler.batch-size}")
    private int batchSize;

    // 지표·로그 태그(reservation_expiration_group_total{trigger="scheduler"}) 호환을 위해 값을 유지한다.
    private static final String TRIGGER = "SCHEDULER";

    // 만료 정리의 유일한 경로(스케줄러). 후보 조회에는 batch-size를 적용하고, 실제 만료는 그룹마다 독립 트랜잭션으로 처리한다.
    // 한 건이 실패해도 나머지 후보는 계속 처리하며, 실패 건은 다음 주기에 다시 조회된다.
    // 그룹 하나를 만료하는 규칙(락 순서·상태 재확인·CONFIRMING 양보)은 transactionService.expireGroup 한 곳에 둔다.
    public int expireAll() {
        List<Long> expiredGroupIds =
                reservationGroupRepository.findExpiredPendingIds(clock.instant(), PageRequest.of(0, batchSize));
        int expiredCount = 0;
        int skippedCount = 0;
        int failedCount = 0;

        for (Long reservationGroupId : expiredGroupIds) {
            try {
                int groupExpiredCount = transactionService.expireGroup(reservationGroupId, TRIGGER);
                if (groupExpiredCount > 0) {
                    expiredCount += groupExpiredCount;
                    metrics.record(TRIGGER, "expired");
                } else {
                    skippedCount++;
                    metrics.record(TRIGGER, "skipped");
                }
            } catch (RuntimeException exception) {
                failedCount++;
                metrics.record(TRIGGER, "failed");
                log.error("Expire reservation group failed. trigger={} reservationGroupId={} reason={}",
                        TRIGGER, reservationGroupId, exception.getMessage(), exception);
            }
        }

        if (!expiredGroupIds.isEmpty()) {
            log.info("Expire reservation batch finished. trigger={} candidateGroupCount={} expiredReservationCount={} skippedGroupCount={} failedGroupCount={}",
                    TRIGGER, expiredGroupIds.size(), expiredCount, skippedCount, failedCount);
        }
        return expiredCount;
    }
}
