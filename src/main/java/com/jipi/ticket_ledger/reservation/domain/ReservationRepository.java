package com.jipi.ticket_ledger.reservation.domain;

import jakarta.persistence.EntityNotFoundException;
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

    /**
     * 예매 그룹의 예약(좌석 포함)을 읽고, 하나도 없으면 404(EntityNotFoundException).
     * 결제 준비·승인·취소처럼 예약이 반드시 있어야 하는 경로의 공용 헬퍼다. 빈 목록을 허용하는 보정·관리자 종결·만료는
     * {@link #findByReservationGroupIdWithSeat} 를 직접 쓴다.
     * <p>
     * default 가 아니라 static 인 이유: 단위 테스트의 Mockito mock 은 default 메서드를 실행하지 않지만,
     * static 헬퍼는 stub 된 조회 메서드를 그대로 호출한다.
     */
    static List<Reservation> requireWithSeat(ReservationRepository repository, Long reservationGroupId) {
        List<Reservation> reservations = repository.findByReservationGroupIdWithSeat(reservationGroupId);
        if (reservations.isEmpty()) {
            throw new EntityNotFoundException("예매를 찾을 수 없습니다.");
        }
        return reservations;
    }
}
