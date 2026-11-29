package com.jipi.ticket_ledger.reservation.domain;

import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ReservationRepository extends JpaRepository<Reservation, Long> {
    @Query("""
            select r
            from Reservation r
            join fetch r.reservationGroup rg
            join fetch r.seat s
            join fetch s.schedule sc
            join fetch sc.event
            where rg.user.id = :userId
              and rg.status in :statusList
            """)
    List<Reservation> findByReservationGroupUserIdAndReservationGroupStatusIn(
            @Param("userId") Long userId,
            @Param("statusList") List<ReservationGroupStatus> statusList,
            Sort sort
    );

    // 예매 그룹의 예약은 항상 좌석과 함께 읽는다. 결제 준비·승인·취소·만료가 모두 좌석을 건드리므로
    // fetch join 없이 읽으면 좌석 수만큼 지연 로딩 쿼리가 추가된다(N+1).
    @Query("""
            select r
            from Reservation r
            join fetch r.seat
            where r.reservationGroup.id = :reservationGroupId
            """)
    List<Reservation> findByReservationGroupIdWithSeat(@Param("reservationGroupId") Long reservationGroupId);
}
