package com.jipi.ticket_ledger.seat.domain;


import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface SeatRepository extends JpaRepository<Seat, Long> {

    // DTO(record) projection. interface projection은 row마다 프록시를 만들고 getter마다 AOP·리플렉션을 거치므로 쓰지 않는다.
    // 좌석 레이아웃(정적): 판매 상태 없이 좌석 구성만. 캐시되므로 상태를 담지 않는다.
    record SeatLayoutRow(Long id, String seatNumber, String grade, Integer price) {
    }

    record SeatStatusCount(Long scheduleId, SeatStatus status, long count) {
    }

    // 예약 생성용. 회차·공연을 함께 읽어 예매 오픈·회차 시작 검증의 지연 로딩 2회를 없앤다.
    @Query("select s from Seat s join fetch s.schedule sc join fetch sc.event where s.id in :seatIds order by s.id asc")
    List<Seat> findAllByIdInOrderByIdAsc(@Param("seatIds") Collection<Long> seatIds);

    // 회차의 전체 좌석 배치. 상태와 무관하게 모든 좌석을 id 순으로 돌려준다(클라이언트가 같은 순서로 그린다).
    @Query("""
            select new com.jipi.ticket_ledger.seat.domain.SeatRepository$SeatLayoutRow(
                   s.id, s.seatNumber, s.grade, s.price)
            from Seat s
            where s.schedule.id = :scheduleId
            order by s.id asc
            """)
    List<SeatLayoutRow> findLayoutByScheduleId(@Param("scheduleId") Long scheduleId);

    // 실시간 잔여석 한 행: 회차 레이아웃 버전 + 예매 가능한 좌석 id(없으면 null).
    record AvailableSeatRow(long layoutVersion, Long seatId) {
    }

    // 실시간 잔여석: 회차 레이아웃 버전과 예매 가능한 좌석 id 를 한 쿼리로(전체 projection 없이).
    // 회차를 기준으로 left join 하므로 잔여석이 없어도 버전 한 행(seatId=null)이 오고, 회차가 없으면 빈 목록이다.
    @Query("""
            select new com.jipi.ticket_ledger.seat.domain.SeatRepository$AvailableSeatRow(sch.layoutVersion, s.id)
            from Schedule sch
            left join Seat s
                   on s.schedule = sch
                  and s.status = com.jipi.ticket_ledger.seat.domain.SeatStatus.AVAILABLE
            where sch.id = :scheduleId
            order by s.id asc
            """)
    List<AvailableSeatRow> findAvailableSeatRowsByScheduleId(@Param("scheduleId") Long scheduleId);

    @Query("""
            select new com.jipi.ticket_ledger.seat.domain.SeatRepository$SeatStatusCount(
                   s.schedule.id, s.status, count(s))
            from Seat s
            where s.schedule.id in :scheduleIds
            group by s.schedule.id, s.status
            """)
    List<SeatStatusCount> countStatusesByScheduleIds(@Param("scheduleIds") Collection<Long> scheduleIds);

}
