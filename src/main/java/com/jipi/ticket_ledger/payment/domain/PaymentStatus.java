package com.jipi.ticket_ledger.payment.domain;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 결제 상태. 각 상태는 {@link Driver} 로 반드시 하나에 분류된다(생성자 인자 필수 — 새 상태는 분류 전까지 컴파일되지 않음).
 * <p>
 * 분류의 용도는 두 가지뿐이다: 예약 만료가 이 결제의 그룹을 건드려도 되는지({@link #blocksReservationExpiry()}),
 * 그리고 회색지대 조회 대상(RECOVERY_SCHEDULER·ADMIN_REVIEW, DB 의 부분 인덱스 조건과 일치 — 스키마 테스트가 확인).
 * 상태 전이 규칙 자체는 {@link Payment} 도메인 메서드가 정한다.
 */
public enum PaymentStatus {
    READY(Driver.USER_REQUEST), // 준비 — 사용자 confirm 이 진행시킨다. 미결제로 만료되면 만료 스케줄러가 FAILED 로 정리한다
    CONFIRMING(Driver.RECOVERY_SCHEDULER), // 승인 진행 중 — 동기 confirm 이 못 끝내면 보정 스케줄러가 수렴
    APPROVED(Driver.USER_REQUEST), // 승인 — 사용자 cancel 요청이 다음 전이를 만든다
    FAILED(Driver.NONE), // 실패(종결)
    CANCELING(Driver.RECOVERY_SCHEDULER), // 취소 진행 중 — 동기 cancel 이 못 끝내면 보정 스케줄러가 수렴
    CANCELED(Driver.NONE), // 취소(종결)
    CONFIRM_REVIEW(Driver.ADMIN_REVIEW), // 승인 결과 판단 불가 → 관리자 종결 대기(좌석 HELD 유지, 자동 보정 제외)
    CANCEL_REVIEW(Driver.ADMIN_REVIEW); // 취소 결과 판단 불가 → 관리자 종결 대기(좌석 BOOKED 유지, 자동 보정 제외)

    /** 이 상태를 소유하는 주체. 만료 스케줄러가 양보해야 하는지(보정·관리자 소유)를 이 값으로 판단한다. */
    public enum Driver {
        /** 사용자 요청(confirm/cancel)이 진행시키는 상태. 다른 스케줄러가 소유하지 않으므로 만료 정리 대상이 될 수 있다(READY). */
        USER_REQUEST,
        /** 회색지대 — 보정 스케줄러가 PG 조회로 수렴시킨다. */
        RECOVERY_SCHEDULER,
        /** 자동 판단 불가 — 관리자 resolve API 만 종결한다. */
        ADMIN_REVIEW,
        /** 종결 상태 — 더 이상 전이 없음. */
        NONE
    }

    private static final Set<PaymentStatus> EXPIRY_BLOCKING = Collections.unmodifiableSet(EnumSet.copyOf(
            Arrays.stream(values()).filter(PaymentStatus::blocksReservationExpiry).toList()));
    private static final Set<PaymentStatus> APPROVED_AT_LEAST_ONCE = Collections.unmodifiableSet(EnumSet.copyOf(
            Arrays.stream(values()).filter(PaymentStatus::hasBeenApproved).toList()));

    private final Driver driver;

    PaymentStatus(Driver driver) {
        this.driver = driver;
    }

    public Driver driver() {
        return driver;
    }

    /**
     * 예약 만료가 이 결제가 걸린 그룹을 건드리면 안 되는가.
     * 보정 스케줄러나 관리자가 소유한 결제는 만료가 좌석을 풀면 이중 판매가 생길 수 있으므로 양보한다(안전 핵심).
     * 실제로 PENDING 그룹에 붙을 수 있는 건 CONFIRMING/CONFIRM_REVIEW 이고, CANCELING/CANCEL_REVIEW 는
     * 그룹이 CONFIRMED 라 만료 후보에 애초에 오지 않는다(포함해도 결과 동일).
     */
    public boolean blocksReservationExpiry() {
        return driver == Driver.RECOVERY_SCHEDULER || driver == Driver.ADMIN_REVIEW;
    }

    /**
     * PG 승인이 한 번이라도 있었던 결제인가(지금 취소 중·취소됨·취소 판단 대기여도 승인은 있었다).
     * 대사(승인 행 판정·우리에만 있는 승인)와 마이페이지 결제 내역이 같은 기준을 쓴다.
     */
    public boolean hasBeenApproved() {
        return switch (this) {
            case APPROVED, CANCELING, CANCELED, CANCEL_REVIEW -> true;
            case READY, CONFIRMING, FAILED, CONFIRM_REVIEW -> false;
        };
    }

    /** {@link #hasBeenApproved()} 인 상태 집합. 대사 규칙·대사 SQL·마이페이지 조회가 함께 쓰는 단일 출처. */
    public static Set<PaymentStatus> approvedAtLeastOnceStatuses() {
        return APPROVED_AT_LEAST_ONCE;
    }

    /** 만료 후보 쿼리와 만료 트랜잭션 가드가 함께 쓰는 단일 출처. */
    public static Set<PaymentStatus> expiryBlockingStatuses() {
        return EXPIRY_BLOCKING;
    }
}
