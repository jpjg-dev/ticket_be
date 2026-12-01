package com.jipi.ticket_ledger.seat.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.EventRepository;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.event.domain.ScheduleRepository;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import com.jipi.ticket_ledger.support.RedisTestContainerSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 좌석 응답 분리(레이아웃 캐시 + 실시간 잔여석 id) 통합 검증. 실제 Postgres·Redis 를 쓴다.
 */
@SpringBootTest(properties = {
        "spring.jpa.show-sql=false",
        "logging.level.org.hibernate.SQL=OFF"
})
@AutoConfigureMockMvc
class SeatLayoutAvailabilityIntegrationTest extends RedisTestContainerSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private ScheduleRepository scheduleRepository;

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private SeatLayoutCommandService seatLayoutCommandService;

    @MockitoSpyBean
    private SeatLayoutDatabaseReader seatLayoutDatabaseReader;

    private Long scheduleId;
    private Seat vip;
    private Seat r1;
    private Seat r2;

    @BeforeEach
    void setUp() {
        LocalDateTime now = LocalDateTime.now();
        String runId = String.valueOf(System.nanoTime());
        Event event = eventRepository.save(new Event("layout-" + runId, "desc", "hall", now, now));
        Schedule schedule = scheduleRepository.save(new Schedule(event, now.plusDays(1), now.plusDays(1).plusHours(2), now));
        scheduleId = schedule.getId();
        vip = seatRepository.save(new Seat(schedule, "A-1", "VIP", 1000, now));
        r1 = seatRepository.save(new Seat(schedule, "A-2", "R", 800, now));
        r2 = seatRepository.save(new Seat(schedule, "A-3", "R", 800, now));
    }

    @Test
    @DisplayName("seat-layout: 전체 좌석을 상태 없이 id 순으로 내려주고, 두 번째 호출은 캐시에서 읽어 DB 를 다시 읽지 않는다")
    void layoutIsCachedAndHasNoSaleState() throws Exception {
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seat-layout", scheduleId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.scheduleId").value(scheduleId))
                    .andExpect(jsonPath("$.layoutVersion").value(1))
                    .andExpect(jsonPath("$.seats.length()").value(3))
                    .andExpect(jsonPath("$.seats[0].id").value(vip.getId()))
                    .andExpect(jsonPath("$.seats[0].seatNumber").value("A-1"))
                    .andExpect(jsonPath("$.seats[0].grade").value("VIP"))
                    .andExpect(jsonPath("$.seats[0].price").value(1000))
                    .andExpect(jsonPath("$.seats[0].status").doesNotExist())
                    .andExpect(jsonPath("$.seats[*].id").value(contains(
                            vip.getId().intValue(), r1.getId().intValue(), r2.getId().intValue())));
        }

        verify(seatLayoutDatabaseReader, times(1)).read(scheduleId);
    }

    @Test
    @DisplayName("seats: 좌석을 선점(HELD)하면 다음 잔여석 조회에서 바로 빠지고, 캐시된 레이아웃에는 그대로 남는다")
    void availabilityReflectsHoldImmediately() throws Exception {
        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seat-layout", scheduleId)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seats", scheduleId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scheduleId").value(scheduleId))
                .andExpect(jsonPath("$.soldOut").value(false))
                .andExpect(jsonPath("$.layoutVersion").value(1))
                .andExpect(jsonPath("$.availableSeatIds").value(contains(
                        vip.getId().intValue(), r1.getId().intValue(), r2.getId().intValue())));

        Seat held = seatRepository.findById(r1.getId()).orElseThrow();
        held.hold();
        seatRepository.save(held);

        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seats", scheduleId))
                .andExpect(jsonPath("$.soldOut").value(false))
                .andExpect(jsonPath("$.availableSeatIds").value(contains(vip.getId().intValue(), r2.getId().intValue())));
        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seat-layout", scheduleId))
                .andExpect(jsonPath("$.seats.length()").value(3));
        verify(seatLayoutDatabaseReader, times(1)).read(scheduleId);
    }

    @Test
    @DisplayName("레이아웃 변경(버전 증가)은 캐시를 비워 다음 레이아웃 조회가 새 버전으로 다시 읽고, 잔여석 응답에도 새 버전이 실린다")
    void layoutVersionBumpEvictsAndReloads() throws Exception {
        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seat-layout", scheduleId))
                .andExpect(jsonPath("$.layoutVersion").value(1));

        long newVersion = seatLayoutCommandService.changeLayout(scheduleId);

        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seats", scheduleId))
                .andExpect(jsonPath("$.layoutVersion").value(newVersion));
        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seat-layout", scheduleId))
                .andExpect(jsonPath("$.layoutVersion").value(2))
                .andExpect(jsonPath("$.seats.length()").value(3));
        verify(seatLayoutDatabaseReader, times(2)).read(scheduleId);
    }

    @Test
    @DisplayName("seats: 모든 좌석이 BOOKED 면 soldOut=true, availableSeatIds 는 빈 목록(기존 매진 의미 유지)")
    void soldOutWhenAllBooked() throws Exception {
        for (Seat seat : List.of(vip, r1, r2)) {
            Seat loaded = seatRepository.findById(seat.getId()).orElseThrow();
            loaded.hold();
            loaded.book();
            seatRepository.save(loaded);
        }

        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seats", scheduleId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.soldOut").value(true))
                .andExpect(jsonPath("$.availableSeatIds").value(empty()));
    }

    @Test
    @DisplayName("회차 매진 여부 일괄 조회는 scheduleIds 100개까지 허용하고, 101개부터 400")
    void availabilityScheduleIdsAreCapped() throws Exception {
        String hundred = java.util.stream.LongStream.rangeClosed(1, 100)
                .mapToObj(Long::toString).collect(java.util.stream.Collectors.joining(","));
        mockMvc.perform(get("/api/v1/event/schedules/availability").param("scheduleIds", hundred))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/event/schedules/availability").param("scheduleIds", hundred + ",101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("없는 회차는 레이아웃·잔여석 모두 404")
    void unknownScheduleIsNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seat-layout", Long.MAX_VALUE))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/event/schedules/{scheduleId}/seats", Long.MAX_VALUE))
                .andExpect(status().isNotFound());
    }
}
