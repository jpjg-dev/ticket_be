package com.jipi.ticket_ledger.event.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

@Getter
@Entity
@Table(name = "schedules")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Schedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "event_id")
    private Event event;

    @Column(nullable = false)
    private LocalDateTime startAt;

    @Column(nullable = false)
    private LocalDateTime endAt;

    @Column(nullable = false)
    private Instant createdAt;

    // 좌석 배치 버전. 좌석 추가·삭제·등급/가격 변경 시 올라가며, 캐시된 좌석 레이아웃의 최신 여부를 판단하는 값이다.
    @Column(nullable = false)
    private long layoutVersion = 1L;

    public Schedule(Event event, LocalDateTime startAt, LocalDateTime endAt, Instant createdAt) {
        this.event = event;
        this.startAt = startAt;
        this.endAt = endAt;
        this.createdAt = createdAt;
    }

    public Schedule(Event event, LocalDateTime startAt, LocalDateTime endAt, LocalDateTime createdAt) {
        this(event, startAt, endAt, createdAt.atZone(ZoneId.systemDefault()).toInstant());
    }

    /**
     * 좌석 레이아웃(좌석 구성·등급·가격)이 바뀌었음을 표시한다. 레이아웃 캐시 무효화와 함께 써야 하므로
     * 직접 호출하지 말고 SeatLayoutCommandService.changeLayout 을 거친다.
     */
    public void bumpLayoutVersion() {
        this.layoutVersion++;
    }
}
