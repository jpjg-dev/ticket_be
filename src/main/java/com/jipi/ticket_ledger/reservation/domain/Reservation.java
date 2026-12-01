package com.jipi.ticket_ledger.reservation.domain;

import com.jipi.ticket_ledger.seat.domain.Seat;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Objects;

@Getter
@Entity
@Table(name = "reservations")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Reservation {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "seat_id")
    private Seat seat;

    // 예약은 항상 그룹에 속한다(V7 NOT NULL). 소유자·만료 시각은 그룹이 가진다(V7 에서 user_id·expires_at 컬럼 삭제).
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "reservation_group_id", nullable = false)
    private ReservationGroup reservationGroup;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ReservationStatus status;

    @Column(nullable = false)
    private Instant reservedAt;

    private Instant canceledAt;

    public Reservation(Seat seat, ReservationGroup reservationGroup, Instant now) {
        this.seat = seat;
        this.reservationGroup = reservationGroup;
        this.status = ReservationStatus.PENDING;
        this.reservedAt = now;
    }

    public void confirm() {
        if (this.status != ReservationStatus.PENDING) throw new IllegalStateException("진행 중이거나 예매가 확정된 상태입니다.");
        this.status = ReservationStatus.CONFIRMED;
    }

    public void cancel(Instant canceledAt) {
        if (this.status != ReservationStatus.PENDING && this.status != ReservationStatus.CONFIRMED) throw new IllegalStateException("진행 중이거나 확정된 예매만 취소할 수 있습니다.");
        Objects.requireNonNull(canceledAt, "예매 취소 시각은 필수입니다.");
        this.status = ReservationStatus.CANCELED;
        this.canceledAt = canceledAt;
    }

    public void expire() {
        if (this.status != ReservationStatus.PENDING) throw new IllegalStateException("대기 상태의 예매만 만료 처리할 수 있습니다.");
        this.status = ReservationStatus.EXPIRED;
    }

    public boolean isPending() {
        return this.status == ReservationStatus.PENDING;
    }
}
