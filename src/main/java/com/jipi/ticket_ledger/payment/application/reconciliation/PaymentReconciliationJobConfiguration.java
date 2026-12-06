package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationItemRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.support.transaction.ResourcelessTransactionManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * PG 거래 대사 Job 정의(#101).
 * <p>
 * <b>Job</b> 은 배치 작업 하나, <b>Step</b> 은 그 안의 단계다. 같은 Job 을 <b>JobParameters</b>(여기서는 대상일 targetDate)로
 * 실행하면 "Job + 식별 파라미터"마다 <b>JobInstance</b> 가 하나 생기고, 실행 시도마다 <b>JobExecution</b> 이 쌓인다.
 * 이 기록은 <b>JobRepository</b> 가 BATCH_* 메타 테이블(V13 마이그레이션)에 남긴다. 그래서
 * 이미 COMPLETED 인 날짜를 다시 실행하면 JobInstanceAlreadyCompleteException 으로 막히고(같은 날 중복 대사 방지),
 * FAILED 인 날짜를 다시 실행하면 새 JobExecution 으로 실패 지점(ExecutionContext 의 커서)부터 재시작한다.
 * <p>
 * Spring Boot 3 에서는 {@code @EnableBatchProcessing} 을 붙이지 않는다. 붙이면 Boot 의 배치 자동 설정
 * (JobRepository·JobLauncher·트랜잭션 매니저 연결, 스키마 설정 속성)이 꺼지고 직접 다 구성해야 한다.
 * 또 {@code spring.batch.job.enabled=false} 로 "기동 시 Job 자동 실행"을 끈다. 이 Job 은 대상일 파라미터가
 * 필요하고, 관리자 API·하루 1회 스케줄러만 실행해야 하기 때문이다.
 * <p>
 * 단일 인스턴스 전제: 인스턴스가 여럿이면 스케줄러가 모두에서 울린다. 같은 날짜는 메타데이터가 막지만
 * 트리거 자체는 #38(ShedLock)으로 함께 보호해야 한다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentReconciliationProperties.class)
public class PaymentReconciliationJobConfiguration {

    public static final String JOB_NAME = "paymentReconciliationJob";
    public static final String TARGET_DATE = "targetDate";

    @Bean
    public Job paymentReconciliationJob(JobRepository jobRepository,
                                        Step compareTossTransactionsStep,
                                        Step findOursOnlyPaymentsStep) {
        // Step1(Toss 거래 → 비교) 이 끝나야 Step2(우리에만 있음) 를 판정할 수 있어 순서대로 잇는다.
        return new JobBuilder(JOB_NAME, jobRepository)
                .start(compareTossTransactionsStep)
                .next(findOursOnlyPaymentsStep)
                .build();
    }

    /**
     * chunk 지향 Step: read() 를 chunkSize 번 → write(묶음) 1회 → 커밋(+ExecutionContext 저장)을 반복한다.
     * 보통은 이 한 묶음이 DB 트랜잭션 하나인데, Reader 가 Toss 를 부르므로 그 동안 DB 를 잡지 않게
     * chunk 트랜잭션을 DB 없는 {@link ResourcelessTransactionManager} 로 둔다. DB 쓰기는 Writer 가 짧게 따로 연다.
     * (빈으로 등록하지 않는다 — PlatformTransactionManager 빈이 둘이 되면 일반 @Transactional 의 기본 매니저가 흔들린다.)
     */
    @Bean
    public Step compareTossTransactionsStep(JobRepository jobRepository,
                                            TossTransactionItemReader tossTransactionItemReader,
                                            TransactionReconciliationWriter transactionReconciliationWriter,
                                            PaymentReconciliationProperties properties) {
        return new StepBuilder("compareTossTransactionsStep", jobRepository)
                .<PaymentGatewayTransaction, PaymentGatewayTransaction>chunk(
                        properties.chunkSize(), new ResourcelessTransactionManager())
                .reader(tossTransactionItemReader)
                .writer(transactionReconciliationWriter)
                .build();
    }

    @Bean
    public Step findOursOnlyPaymentsStep(JobRepository jobRepository,
                                         PlatformTransactionManager transactionManager,
                                         OursOnlyReconciliationTasklet oursOnlyReconciliationTasklet) {
        return new StepBuilder("findOursOnlyPaymentsStep", jobRepository)
                .tasklet(oursOnlyReconciliationTasklet, transactionManager)
                .build();
    }

    // @StepScope: Step 이 실행될 때마다 새로 만들어지는 빈이다. 그래서 실행마다 다른 JobParameters(대상일)를
    // #{jobParameters[...]} 로 주입받고, 읽기 상태(버퍼·커서)가 실행 간에 섞이지 않는다.
    @Bean
    @StepScope
    public TossTransactionItemReader tossTransactionItemReader(
            @Value("#{jobParameters['" + TARGET_DATE + "']}") LocalDate targetDate,
            @Value("${app.time.service-zone}") String serviceZone,
            PaymentGateway paymentGateway,
            PaymentReconciliationProperties properties) {
        return new TossTransactionItemReader(paymentGateway,
                ReconciliationWindow.of(targetDate, ZoneId.of(serviceZone)), properties.pageSize());
    }

    @Bean
    @StepScope
    public TransactionReconciliationWriter transactionReconciliationWriter(
            @Value("#{jobParameters['" + TARGET_DATE + "']}") LocalDate targetDate,
            @Value("${app.time.service-zone}") String serviceZone,
            PaymentRepository paymentRepository,
            PaymentReconciliationItemRepository itemRepository,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        return new TransactionReconciliationWriter(paymentRepository, itemRepository,
                new TransactionTemplate(transactionManager), ReconciliationWindow.of(targetDate, ZoneId.of(serviceZone)), clock);
    }

    @Bean
    @StepScope
    public OursOnlyReconciliationTasklet oursOnlyReconciliationTasklet(
            @Value("#{jobParameters['" + TARGET_DATE + "']}") LocalDate targetDate,
            @Value("${app.time.service-zone}") String serviceZone,
            PaymentReconciliationItemRepository itemRepository,
            Clock clock) {
        return new OursOnlyReconciliationTasklet(itemRepository, ReconciliationWindow.of(targetDate, ZoneId.of(serviceZone)), clock);
    }
}
