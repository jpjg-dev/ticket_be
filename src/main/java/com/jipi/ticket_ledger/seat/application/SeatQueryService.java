package com.jipi.ticket_ledger.seat.application;

import com.jipi.ticket_ledger.event.application.cache.CacheAsideLoader;
import com.jipi.ticket_ledger.seat.application.cache.SeatLayoutCache;
import com.jipi.ticket_ledger.seat.application.model.ScheduleSeatAvailabilityResponse;
import com.jipi.ticket_ledger.seat.application.model.SeatAvailabilityResponse;
import com.jipi.ticket_ledger.seat.application.model.SeatLayoutResponse;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 좌석 조회. 응답을 둘로 나눈다.
 * <ul>
 *   <li>레이아웃(정적): 좌석 구성·등급·가격. Redis Cache-Aside(공연 상세 캐시와 같은 CacheAsideLoader).</li>
 *   <li>잔여석(실시간): 예매 가능한 좌석 id 와 매진 여부. 캐시하지 않는다.</li>
 * </ul>
 * 두 응답은 layoutVersion 으로 맞춘다. 최종 중복 예매 방지는 예약 시점의 Redis 락 + 낙관적 락이 맡는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SeatQueryService {

    // 회차 매진 여부 일괄 조회 상한(API 계약). 넘으면 400. 클라이언트는 이 개수 단위로 나눠 호출한다.
    public static final int MAX_AVAILABILITY_SCHEDULE_IDS = 100;

    private final SeatRepository seatRepository;
    private final SeatLayoutCache seatLayoutCache;
    private final SeatLayoutDatabaseReader seatLayoutDatabaseReader;
    private final CacheAsideLoader cacheAsideLoader;

    public SeatLayoutResponse getSeatLayout(Long scheduleId) {
        return cacheAsideLoader.load("seat:layout::" + scheduleId,
                () -> seatLayoutCache.find(scheduleId),
                () -> seatLayoutDatabaseReader.read(scheduleId),
                layout -> seatLayoutCache.put(scheduleId, layout));
    }

    // 만료 예약 정리는 조회 경로에서 하지 않는다. 예약 만료 스케줄러(expireAll)가 전담하며,
    // 만료 후 재판매까지 스케줄러 주기만큼의 지연을 허용한다.
    public ScheduleSeatAvailabilityResponse getSeats(Long scheduleId) {
        long startNanos = System.nanoTime();
        // 레이아웃 버전과 잔여석 id 를 한 쿼리로 읽는다(회차가 없으면 행이 없다).
        List<SeatRepository.AvailableSeatRow> rows = seatRepository.findAvailableSeatRowsByScheduleId(scheduleId);
        if (rows.isEmpty()) {
            throw new EntityNotFoundException("회차를 찾을 수 없습니다.");
        }
        long layoutVersion = rows.getFirst().layoutVersion();
        List<Long> availableSeatIds = rows.stream()
                .map(SeatRepository.AvailableSeatRow::seatId)
                .filter(Objects::nonNull)
                .toList();

        // 예매 가능 좌석이 하나라도 있으면 매진이 아니므로 상태 집계 쿼리를 생략한다.
        boolean soldOut = availableSeatIds.isEmpty() && getScheduleAvailability(List.of(scheduleId)).stream()
                .findFirst()
                .map(SeatAvailabilityResponse::soldOut)
                .orElse(false);

        log.debug("event=SEAT_LOOKUP_PROFILE scheduleId={} serviceTotalMs={} availableCount={} soldOut={}",
                scheduleId, (System.nanoTime() - startNanos) / 1_000_000.0, availableSeatIds.size(), soldOut);
        return new ScheduleSeatAvailabilityResponse(scheduleId, soldOut, layoutVersion, availableSeatIds);
    }

    @Transactional(readOnly = true)
    public List<SeatAvailabilityResponse> getScheduleAvailability(Collection<Long> scheduleIds) {
        Set<Long> distinctScheduleIds = scheduleIds.stream()
                .filter(id -> id != null && id > 0)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (distinctScheduleIds.isEmpty()) {
            return List.of();
        }
        if (distinctScheduleIds.size() > MAX_AVAILABILITY_SCHEDULE_IDS) {
            // PUBLIC API 라 상한이 없으면 큰 IN 쿼리를 유도할 수 있다. 초과는 400(IllegalArgumentException).
            throw new IllegalArgumentException("회차 매진 여부는 한 번에 최대 " + MAX_AVAILABILITY_SCHEDULE_IDS + "개까지 조회할 수 있습니다.");
        }

        Map<Long, EnumMap<SeatStatus, Long>> countsByScheduleId = seatRepository
                .countStatusesByScheduleIds(distinctScheduleIds)
                .stream()
                .collect(Collectors.groupingBy(
                        SeatRepository.SeatStatusCount::scheduleId,
                        Collectors.toMap(SeatRepository.SeatStatusCount::status,
                                SeatRepository.SeatStatusCount::count, Long::sum,
                                () -> new EnumMap<>(SeatStatus.class))
                ));

        return distinctScheduleIds.stream()
                .map(scheduleId -> toAvailabilityResponse(scheduleId, countsByScheduleId.get(scheduleId)))
                .toList();
    }

    private SeatAvailabilityResponse toAvailabilityResponse(Long scheduleId, Map<SeatStatus, Long> counts) {
        long available = getCount(counts, SeatStatus.AVAILABLE);
        long held = getCount(counts, SeatStatus.HELD);
        long booked = getCount(counts, SeatStatus.BOOKED);
        return new SeatAvailabilityResponse(scheduleId, available == 0 && held == 0 && booked > 0,
                available, held, booked);
    }

    private long getCount(Map<SeatStatus, Long> counts, SeatStatus status) {
        return counts == null ? 0 : counts.getOrDefault(status, 0L);
    }
}
