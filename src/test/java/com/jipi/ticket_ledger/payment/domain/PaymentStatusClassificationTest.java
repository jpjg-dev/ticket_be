package com.jipi.ticket_ledger.payment.domain;

import com.jipi.ticket_ledger.payment.domain.PaymentStatus.Driver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 결제 상태 분류(스케줄러 담당 경계)의 완전성·일관성 검증.
 * <p>
 * 분류는 {@link PaymentStatus} 생성자 인자({@link Driver})라 새 상태는 분류 전까지 컴파일되지 않는다.
 * 이 테스트는 분류 목록을 복제하지 않고, 분류에서 파생되는 규칙(만료 차단 집합)이 안전 불변식을 지키는지 확인한다.
 */
class PaymentStatusClassificationTest {

    @ParameterizedTest
    @EnumSource(PaymentStatus.class)
    @DisplayName("모든 결제 상태는 정확히 하나의 담당 주체(Driver)로 분류된다")
    void everyStatusHasExactlyOneDriver(PaymentStatus status) {
        assertNotNull(status.driver(), status + " 의 담당 주체가 분류되지 않았다");
    }

    @Test
    @DisplayName("분류 범주는 모두 실제로 쓰인다(죽은 범주 없음)")
    void everyDriverIsUsed() {
        Set<Driver> used = Arrays.stream(PaymentStatus.values())
                .map(PaymentStatus::driver)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(Driver.class)));
        assertEquals(EnumSet.allOf(Driver.class), used);
    }

    @Test
    @DisplayName("만료 차단 집합은 분류에서 파생되며, 후보 쿼리·만료 가드가 쓰는 단일 출처와 같다")
    void expiryBlockingSetIsDerivedFromClassification() {
        Set<PaymentStatus> derived = Arrays.stream(PaymentStatus.values())
                .filter(status -> status.driver() == Driver.RECOVERY_SCHEDULER || status.driver() == Driver.ADMIN_REVIEW)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(PaymentStatus.class)));

        assertEquals(derived, PaymentStatus.expiryBlockingStatuses());
        PaymentStatus.expiryBlockingStatuses().forEach(status -> assertTrue(status.blocksReservationExpiry()));
    }

    @Test
    @DisplayName("안전 핵심: 결제됐을 수도 있는 CONFIRMING/CONFIRM_REVIEW 는 만료를 막고, 미결제 READY 는 만료를 허용한다")
    void expirySafetyInvariants() {
        // 이 둘이 빠지면 HELD 좌석이 풀려 이중 판매가 생긴다.
        assertTrue(PaymentStatus.CONFIRMING.blocksReservationExpiry());
        assertTrue(PaymentStatus.CONFIRM_REVIEW.blocksReservationExpiry());
        // READY(결제 시도 전)까지 막으면 미결제 선점 좌석이 영영 풀리지 않는다.
        assertFalse(PaymentStatus.READY.blocksReservationExpiry());
    }

    @Test
    @DisplayName("종결 상태는 만료를 막지 않고, 만료 차단 상태는 종결이 아니다")
    void terminalStatusesNeverBlockExpiry() {
        Arrays.stream(PaymentStatus.values())
                .filter(status -> status.driver() == Driver.NONE)
                .forEach(status -> assertFalse(status.blocksReservationExpiry(), status + " 는 종결인데 만료를 막는다"));
    }
}
