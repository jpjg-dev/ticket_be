package com.jipi.ticket_ledger.payment.infrastructure.review;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentManualResolutionAuditStore;
import com.jipi.ticket_ledger.payment.application.review.PaymentManualResolution;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.sql.Types;

@Component
@RequiredArgsConstructor
public class JdbcPaymentManualResolutionAuditStore implements PaymentManualResolutionAuditStore {

    private static final String INSERT_SQL = """
            INSERT INTO payment_manual_resolution_audit (
                payment_id, from_status, to_status, review_reason, admin_user_id, reason, resolved_at
            ) VALUES (
                :paymentId, :fromStatus, :toStatus, :reviewReason, :adminUserId, :reason, :resolvedAt
            )
            """;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    // 상태 전이와 감사 기록이 원자적이어야 하므로 호출자 트랜잭션을 강제한다.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(PaymentManualResolution resolution) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("paymentId", resolution.paymentId())
                .addValue("fromStatus", resolution.fromStatus().name())
                .addValue("toStatus", resolution.toStatus().name())
                .addValue("reviewReason",
                        resolution.reviewReason() == null ? null : resolution.reviewReason().name(), Types.VARCHAR)
                .addValue("adminUserId", resolution.adminUserId())
                .addValue("reason", resolution.reason())
                .addValue("resolvedAt", Timestamp.from(resolution.resolvedAt()));
        jdbcTemplate.update(INSERT_SQL, parameters);
    }
}
