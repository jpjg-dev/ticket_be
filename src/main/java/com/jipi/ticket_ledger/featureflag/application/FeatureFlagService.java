package com.jipi.ticket_ledger.featureflag.application;

import com.jipi.ticket_ledger.featureflag.domain.QueueFeatureFlag;
import com.jipi.ticket_ledger.featureflag.domain.QueueFeatureFlagRepository;
import com.jipi.ticket_ledger.featureflag.domain.QueueMode;
import com.jipi.ticket_ledger.featureflag.domain.QueueModeSnapshot;
import com.jipi.ticket_ledger.global.log.LogEvents;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

@Slf4j
@Service
@RequiredArgsConstructor
public class FeatureFlagService {

    private final QueueFeatureFlagRepository queueFeatureFlagRepository;
    private final Clock clock;

    @Transactional(readOnly = true)
    public QueueModeSnapshot getCurrentQueueMode() {
        return getQueueFeatureFlag().snapshot();
    }

    /**
     * 요청 경로의 큐 모드. 1행 테이블을 PK 로 직접 읽는다(#96). Redis 와 무관하므로 Redis 장애 시에도
     * OFF 모드는 대기열 검사 없이 진행하고(좌석 락 단계에서 503), ENFORCED 모드는 대기열 저장소 장애가 503 이 된다.
     */
    @Transactional(readOnly = true)
    public QueueMode getQueueModeForRuntime() {
        return getQueueFeatureFlag().getQueueMode();
    }

    @Transactional
    public QueueModeSnapshot updateQueueMode(QueueMode queueMode, long expectedVersion) {
        int updatedCount = queueFeatureFlagRepository.updateModeIfVersionMatches(
                QueueFeatureFlag.SINGLETON_ID,
                queueMode,
                clock.instant(),
                expectedVersion
        );
        if (updatedCount != 1) {
            throw new FeatureFlagVersionConflictException();
        }

        QueueModeSnapshot current = getQueueFeatureFlag().snapshot();
        log.info("event={} flag=queueMode newMode={} version={}",
                LogEvents.FEATURE_FLAG_QUEUE_MODE_CHANGED, current.queueMode(), current.version());
        return current;
    }

    private QueueFeatureFlag getQueueFeatureFlag() {
        return queueFeatureFlagRepository.findById(QueueFeatureFlag.SINGLETON_ID)
                .orElseThrow(() -> new IllegalStateException("Queue feature flag is not initialized"));
    }
}
