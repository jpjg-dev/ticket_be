package com.jipi.ticket_ledger.payment.domain;

public enum PaymentStatus {
    READY, // 준비
    CONFIRMING, // 승인 진행 중
    APPROVED, // 승인
    FAILED, // 실패
    CANCELING, // 취소 진행 중
    CANCELED, // 취소
    CONFIRM_REVIEW, // 승인 결과 판단 불가 → 관리자 종결 대기(좌석 HELD 유지, 자동 보정 제외)
    CANCEL_REVIEW // 취소 결과 판단 불가 → 관리자 종결 대기(좌석 BOOKED 유지, 자동 보정 제외)
}
