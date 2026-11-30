package com.jipi.ticket_ledger.event.presentation;

import com.jipi.ticket_ledger.event.application.EventQueryService;
import com.jipi.ticket_ledger.seat.application.SeatQueryService;
import com.jipi.ticket_ledger.event.application.model.EventDetailResponse;
import com.jipi.ticket_ledger.event.application.model.EventListResponse;
import com.jipi.ticket_ledger.seat.application.model.SeatAvailabilityResponse;
import com.jipi.ticket_ledger.seat.application.model.ScheduleSeatAvailabilityResponse;
import com.jipi.ticket_ledger.seat.application.model.SeatLayoutResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Collection;
import java.util.List;

@Tag(name = "Event API", description = "공연/회차/좌석 조회 API")
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/event")
public class EventController {

    private final EventQueryService eventQueryService;
    private final SeatQueryService seatQueryService;

    @Operation(summary = "공연 목록 조회", description = "공연 목록과 회차 요약 정보를 조회합니다.")
    @GetMapping
    public List<EventListResponse> getEvents() {
        return eventQueryService.getEvents().events();
    }

    @Operation(summary = "공연 상세 조회", description = "공연 상세와 회차 정보를 조회합니다.")
    @GetMapping("/{eventId}")
    public EventDetailResponse getEvent(@PathVariable Long eventId) {
        return eventQueryService.getEvent(eventId);
    }

    @Operation(summary = "회차 좌석 레이아웃 조회(캐시)",
            description = "회차의 전체 좌석 구성(좌석번호·등급·가격)을 판매 상태 없이 조회합니다. Redis에 캐시되며, "
                    + "layoutVersion이 잔여석 조회 응답과 다를 때만 다시 받으면 됩니다. 회차가 없으면 404.")
    @GetMapping("/schedules/{scheduleId}/seat-layout")
    public SeatLayoutResponse getSeatLayout(@PathVariable Long scheduleId) {
        return seatQueryService.getSeatLayout(scheduleId);
    }

    @Operation(summary = "회차 실시간 잔여석 조회",
            description = "예매 가능한 좌석 id 목록과 매진 여부, 현재 레이아웃 버전을 조회합니다(캐시하지 않음). "
                    + "매진이면 availableSeatIds는 빈 목록입니다. 회차가 없으면 404.")
    @GetMapping("/schedules/{scheduleId}/seats")
    public ScheduleSeatAvailabilityResponse getSeats(@PathVariable Long scheduleId) {
        return seatQueryService.getSeats(scheduleId);
    }

    @Operation(summary = "회차 매진 여부 일괄 조회", description = "여러 회차의 좌석 상태 요약과 매진 여부를 조회합니다.")
    @GetMapping("/schedules/availability")
    public List<SeatAvailabilityResponse> getScheduleAvailability(@RequestParam Collection<Long> scheduleIds) {
        return seatQueryService.getScheduleAvailability(scheduleIds);
    }
}
