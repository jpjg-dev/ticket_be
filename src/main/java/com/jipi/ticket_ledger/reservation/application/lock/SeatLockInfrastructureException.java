package com.jipi.ticket_ledger.reservation.application.lock;

public class SeatLockInfrastructureException extends RuntimeException {

    public SeatLockInfrastructureException(Throwable cause) {
        super("좌석 잠금 저장소를 사용할 수 없습니다.", cause);
    }
}
