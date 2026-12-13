package com.jipi.ticket_ledger.reservation.presentation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jipi.ticket_ledger.auth.infrastructure.JwtTokenProvider;
import com.jipi.ticket_ledger.global.exception.GlobalExceptionHandler;
import com.jipi.ticket_ledger.global.security.CsrfOriginFilter;
import com.jipi.ticket_ledger.reservation.application.ReservationCommandService;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockInfrastructureException;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = ReservationController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class ReservationControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ReservationCommandService reservationCommandService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private CsrfOriginFilter csrfOriginFilter;

    @MockitoBean
    private UserRepository userRepository;

    @Test
    @DisplayName("예약 생성 성공 시 200과 reservationGroupId를 반환한다")
    void createReservationSuccess() throws Exception {
        when(reservationCommandService.createReservation(eq(1L), eq(5L), eq(List.of(10L)), eq(null)))
                .thenReturn(1L);

        mockMvc.perform(post("/api/v1/reservations")
                        .with(authenticationPrincipal(1L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateReservationRequestFixture(5L, null, List.of(10L)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservationGroupId").value(1L));
    }

    @Test
    @DisplayName("요청값 validation 실패 시 400을 반환한다")
    void createReservationValidationFail() throws Exception {
        mockMvc.perform(post("/api/v1/reservations")
                        .with(authenticationPrincipal(1L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("사용자/좌석이 없으면 404를 반환한다")
    void createReservationNotFound() throws Exception {
        when(reservationCommandService.createReservation(eq(1L), eq(5L), eq(List.of(999L)), eq(null)))
                .thenThrow(new EntityNotFoundException("좌석을 찾을 수 없습니다."));

        mockMvc.perform(post("/api/v1/reservations")
                        .with(authenticationPrincipal(1L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateReservationRequestFixture(5L, null, List.of(999L)))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    @DisplayName("좌석 락 저장소 장애(Redis 장애·회로 OPEN)는 DB 폴백 없이 503 + Retry-After 로 응답한다")
    void createReservationSeatLockInfrastructureFailureReturnsServiceUnavailable() throws Exception {
        when(reservationCommandService.createReservation(eq(1L), eq(5L), eq(List.of(10L)), eq(null)))
                .thenThrow(new SeatLockInfrastructureException(new RuntimeException("redis down")));

        mockMvc.perform(post("/api/v1/reservations")
                        .with(authenticationPrincipal(1L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateReservationRequestFixture(5L, null, List.of(10L)))))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("SEAT_LOCK_TEMPORARILY_UNAVAILABLE"));
    }

    @ParameterizedTest(name = "seatIds={0}")
    @ValueSource(strings = {"[null,1]", "[1,null]", "[null]", "[0]", "[-1]", "[1,-5]"})
    @DisplayName("#104 좌석 ID 원소가 null 이거나 1 미만이면 서비스에 들어가지 않고 400 으로 끝난다")
    void createReservationRejectsInvalidSeatIdElement(String seatIds) throws Exception {
        mockMvc.perform(post("/api/v1/reservations")
                        .with(authenticationPrincipal(1L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scheduleId\":5,\"seatIds\":" + seatIds + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("좌석 ID가 올바르지 않습니다."));

        verifyNoInteractions(reservationCommandService);
    }

    private record CreateReservationRequestFixture(Long scheduleId, String queueToken, List<Long> seatIds) {
    }

    private RequestPostProcessor authenticationPrincipal(Long userId) {
        return request -> {
            SecurityContextHolder.getContext()
                    .setAuthentication(new UsernamePasswordAuthenticationToken(userId, null));
            return request;
        };
    }
}
