package com.jipi.ticket_ledger.seat.application;

import com.jipi.ticket_ledger.event.domain.ScheduleRepository;
import com.jipi.ticket_ledger.seat.application.model.SeatLayoutItem;
import com.jipi.ticket_ledger.seat.application.model.SeatLayoutResponse;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 캐시 미스 시 좌석 레이아웃을 DB 에서 읽는다. 버전과 좌석 목록을 한 읽기 트랜잭션에서 맞춰 읽는다. */
@Component
@RequiredArgsConstructor
public class SeatLayoutDatabaseReader {

    private final ScheduleRepository scheduleRepository;
    private final SeatRepository seatRepository;

    @Transactional(readOnly = true)
    public SeatLayoutResponse read(Long scheduleId) {
        long layoutVersion = scheduleRepository.findLayoutVersionById(scheduleId)
                .orElseThrow(() -> new EntityNotFoundException("회차를 찾을 수 없습니다."));
        return new SeatLayoutResponse(scheduleId, layoutVersion, seatRepository.findLayoutByScheduleId(scheduleId).stream()
                .map(row -> new SeatLayoutItem(row.id(), row.seatNumber(), row.grade(), row.price()))
                .toList());
    }
}
