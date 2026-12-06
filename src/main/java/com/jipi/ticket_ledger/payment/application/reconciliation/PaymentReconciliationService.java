package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationItem;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationItemRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.JobParametersInvalidException;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.repository.JobRestartException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * 거래 대사 실행·조회(#101). 관리자 API 와 하루 1회 스케줄러가 같은 진입점을 쓴다.
 */
@Slf4j
@Service
public class PaymentReconciliationService {

    private final JobLauncher jobLauncher;
    private final Job paymentReconciliationJob;
    private final PaymentReconciliationItemRepository itemRepository;
    private final Clock clock;
    private final ZoneId serviceZone;

    public PaymentReconciliationService(JobLauncher jobLauncher,
                                        @Qualifier("paymentReconciliationJob") Job paymentReconciliationJob,
                                        PaymentReconciliationItemRepository itemRepository,
                                        Clock clock,
                                        @Value("${app.time.service-zone}") String serviceZone) {
        this.jobLauncher = jobLauncher;
        this.paymentReconciliationJob = paymentReconciliationJob;
        this.itemRepository = itemRepository;
        this.clock = clock;
        this.serviceZone = ZoneId.of(serviceZone);
    }

    /**
     * 대상일 대사를 실행한다(동기, 끝날 때까지 기다린다). 대상일은 어제 이전만 받는다 — 오늘 거래는 아직 쌓이는 중이라
     * 오늘을 COMPLETED 로 남기면 그날을 다시 돌릴 수 없게 되기 때문이다.
     * 같은 날짜가 이미 COMPLETED 면 JobRepository 가 막는다(메타 테이블의 JobInstance 기준).
     */
    public PaymentReconciliationRun run(LocalDate targetDate) {
        LocalDate today = LocalDate.now(clock.withZone(serviceZone));
        if (!targetDate.isBefore(today)) {
            throw new IllegalArgumentException("대사 대상일은 어제 이전이어야 합니다: " + targetDate);
        }
        JobParameters parameters = new JobParametersBuilder()
                .addLocalDate(PaymentReconciliationJobConfiguration.TARGET_DATE, targetDate)
                .toJobParameters();
        log.info("event={} targetDate={}", LogEvents.PAYMENT_RECONCILIATION_START, targetDate);
        try {
            JobExecution execution = jobLauncher.run(paymentReconciliationJob, parameters);
            log.info("event={} targetDate={} status={} exitCode={}", LogEvents.PAYMENT_RECONCILIATION_COMPLETE,
                    targetDate, execution.getStatus(), execution.getExitStatus().getExitCode());
            return new PaymentReconciliationRun(targetDate, execution.getStatus().name(),
                    execution.getExitStatus().getExitCode());
        } catch (JobInstanceAlreadyCompleteException exception) {
            throw new IllegalStateException("이미 대사를 마친 날짜입니다: " + targetDate);
        } catch (JobExecutionAlreadyRunningException exception) {
            throw new IllegalStateException("같은 날짜 대사가 실행 중입니다: " + targetDate);
        } catch (JobRestartException | JobParametersInvalidException exception) {
            throw new IllegalStateException("대사를 실행할 수 없습니다: " + targetDate, exception);
        }
    }

    /** 관리자 검토 대상: 대상일의 불일치만(MATCHED 제외). */
    @Transactional(readOnly = true)
    public List<PaymentReconciliationItem> findMismatches(LocalDate targetDate) {
        return itemRepository.findByTargetDateAndResultNotOrderByIdAsc(targetDate, PaymentReconciliationResult.MATCHED);
    }

    public record PaymentReconciliationRun(LocalDate targetDate, String status, String exitCode) {
    }
}
