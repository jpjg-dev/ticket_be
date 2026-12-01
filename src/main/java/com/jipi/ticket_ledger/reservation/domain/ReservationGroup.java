package com.jipi.ticket_ledger.reservation.domain;

import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

@Getter
@Entity
@Table(name = "reservation_groups")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ReservationGroup {
    public static final int MAX_SEAT_COUNT = 2;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id")
    private User user;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ReservationGroupStatus status;

    public ReservationGroup(User user, Instant now, Instant expiresAt) {
        this.user = user;
        this.createdAt = now;
        this.expiresAt = expiresAt;
        this.status = ReservationGroupStatus.PENDING;
    }

    public boolean isExpiredAt(Instant now) {
        return !this.expiresAt.isAfter(now);
    }

    public void confirm() {
        if (this.status != ReservationGroupStatus.PENDING) {
            throw new IllegalStateException("대기 상태의 예매 묶음만 확정할 수 있습니다.");
        }
        this.status = ReservationGroupStatus.CONFIRMED;
    }

    public void cancel() {
        if (this.status != ReservationGroupStatus.CONFIRMED) {
            throw new IllegalStateException("확정된 예매 묶음만 취소할 수 있습니다.");
        }
        this.status = ReservationGroupStatus.CANCELED;
    }

    public void expire() {
        if (this.status != ReservationGroupStatus.PENDING) {
            throw new IllegalStateException("대기 상태의 예매 묶음만 만료 처리할 수 있습니다.");
        }
        this.status = ReservationGroupStatus.EXPIRED;
    }

    public void validateReadyPayment(List<Reservation> reservations, Instant now) {
        boolean hasInvalidReservation = reservations.stream()
                .anyMatch(reservation -> reservation.getStatus() != ReservationStatus.PENDING);

        if (hasInvalidReservation) {
            throw new IllegalStateException("결제 대기 중인 예매만 결제를 시작할 수 있습니다.");
        }

        // 검증만 하고 상태는 바꾸지 않는다. 만료 전이는 스케줄러(ReservationExpirationTransactionService.expireGroup,
        // 만료 금지 가드 적용) 전담이다. 예전에는 여기서 메모리상 만료시킨 뒤 예외로 롤백돼 무해했는데, 롤백에 기대지 않게 한다.
        if (isExpiredAt(now)) {
            throw new IllegalStateException("예매 시간이 만료되어 결제를 시작할 수 없습니다.");
        }
    }

    public Integer seatTotalAmount(List<Reservation> reservations) {
        return reservations.stream()
                .mapToInt(reservation -> reservation.getSeat().getPrice())
                .sum();
    }

    public void expireReservations(List<Reservation> reservations) {
        expire();
        reservations.forEach(reservation -> {
            reservation.expire();
            reservation.getSeat().release();
        });
    }
}
