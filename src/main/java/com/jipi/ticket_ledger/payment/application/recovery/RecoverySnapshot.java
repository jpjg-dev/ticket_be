package com.jipi.ticket_ledger.payment.application.recovery;

import java.time.Instant;

/**
 * readonly 트랜잭션 안에서 CONFIRMING 결제로부터 뽑아낸 원시값 스냅샷.
 * 엔티티/컬렉션을 트랜잭션 밖으로 흘리지 않기 위해(LazyInitializationException 방지)
 * 결정에 필요한 값만 primitive 로 materialize 한다.
 */
record RecoverySnapshot(
        Long paymentId,
        String orderId,
        // 승인 요청 때 저장한 결제키. V14 전이거나 배포 중 구버전 인스턴스가 만든 CONFIRMING 행은 null 이고 orderId 로 조회한다.
        String requestedPaymentKey,
        Instant confirmingAt,
        Integer expectedAmount,
        String currency,
        boolean reservationHeld
) {
}
