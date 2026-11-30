package com.jipi.ticket_ledger.event.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface ScheduleRepository extends JpaRepository<Schedule, Long> {

    List<Schedule> findByEventIdOrderByStartAtAsc(Long eventId);

    List<Schedule> findByEventIdInOrderByStartAtAsc(Collection<Long> eventIds);

    List<Schedule> findByEventIdAndStartAtAfterOrderByStartAtAsc(Long eventId, LocalDateTime startAt);

    List<Schedule> findByEventIdInAndStartAtAfterOrderByStartAtAsc(Collection<Long> eventIds, LocalDateTime startAt);

    // 실시간 잔여석 응답에 싣는 좌석 레이아웃 버전(엔티티 로드 없이 값만).
    @Query("select s.layoutVersion from Schedule s where s.id = :scheduleId")
    Optional<Long> findLayoutVersionById(@Param("scheduleId") Long scheduleId);

}
