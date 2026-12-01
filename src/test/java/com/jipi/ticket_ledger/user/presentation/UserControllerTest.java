package com.jipi.ticket_ledger.user.presentation;

import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.auth.infrastructure.JwtTokenProvider;
import com.jipi.ticket_ledger.global.observability.JdbcBorrowerRoleContext;
import com.jipi.ticket_ledger.global.exception.GlobalExceptionHandler;
import com.jipi.ticket_ledger.global.security.CsrfOriginFilter;
import com.jipi.ticket_ledger.user.application.MyPageQueryService;
import com.jipi.ticket_ledger.user.application.UserCommandService;
import com.jipi.ticket_ledger.user.application.UserQueryService;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import com.jipi.ticket_ledger.user.application.model.ResponseMeDTO;
import com.jipi.ticket_ledger.user.application.model.ResponseMyPageDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = UserController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class UserControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private UserCommandService userCommandService;

    @MockitoBean
    private UserQueryService userQueryService;

    @MockitoBean
    private MyPageQueryService myPageQueryService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private JdbcBorrowerRoleContext borrowerRoleContext;

    @MockitoBean
    private CsrfOriginFilter csrfOriginFilter;

    @MockitoBean
    private UserRepository userRepository;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("POST /api/v1/users/signup: 길이 규칙 위반(비밀번호 8자 미만·72바이트 초과, 이름 50자·이메일 100자 초과)은 400, 가입하지 않는다")
    void signUpRejectsLengthViolations() throws Exception {
        String validEmail = "user@test.com";
        // 로컬 파트(64자 한도)는 짧게 두고 도메인을 늘려 @Email 이 아니라 @Size(max=100) 가 막도록 한다.
        String longEmail = "u@" + "a".repeat(60) + "." + "b".repeat(34) + ".com"; // 2+60+1+34+4 = 101자
        for (String[] fields : List.of(
                new String[]{validEmail, "테스터", "abc1234"},                       // 7자
                new String[]{validEmail, "테스터", "가".repeat(24) + "a1"},           // 26자지만 74바이트
                new String[]{validEmail, "가".repeat(51), "password1"},
                new String[]{longEmail, "테스터", "password1"})) {
            mockMvc.perform(post("/api/v1/users/signup")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"%s\",\"name\":\"%s\",\"password\":\"%s\"}"
                                    .formatted(fields[0], fields[1], fields[2])))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
        verifyNoInteractions(userCommandService);
    }

    @Test
    @DisplayName("POST /api/v1/users/signup: 경계값(비밀번호 8자·72바이트, 이름 50자, 이메일 100자)은 통과한다")
    void signUpAcceptsBoundaryValues() throws Exception {
        String password72Bytes = "가".repeat(23) + "a1q"; // 69 + 3 = 72바이트
        when(userCommandService.signUp(any(), any(), any())).thenReturn("ok");

        for (String[] fields : List.of(
                new String[]{"a@test.com", "가".repeat(50), "abcd1234"},
                new String[]{"u@" + "a".repeat(60) + "." + "b".repeat(33) + ".com", "테스터", "abcd1234"}, // 이메일 100자
                new String[]{"b@test.com", "테스터", password72Bytes})) {
            mockMvc.perform(post("/api/v1/users/signup")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"%s\",\"name\":\"%s\",\"password\":\"%s\"}"
                                    .formatted(fields[0], fields[1], fields[2])))
                    .andExpect(status().is2xxSuccessful());
        }
    }
    @Test
    @DisplayName("GET /api/v1/users/me: 로그인 사용자 기본 정보를 반환한다")
    void getMyInfoSuccess() throws Exception {
        when(userQueryService.getMyInfo(1L))
                .thenReturn(new ResponseMeDTO(1L, "user@test.com", "테스터", "ROLE_USER", "ACTIVE"));
        SecurityContextHolder.getContext().setAuthentication(authenticationPrincipal(1L));

        mockMvc.perform(get("/api/v1/users/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1L))
                .andExpect(jsonPath("$.email").value("user@test.com"))
                .andExpect(jsonPath("$.name").value("테스터"))
                .andExpect(jsonPath("$.role").value("ROLE_USER"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        verify(userQueryService).getMyInfo(1L);
    }

    @Test
    @DisplayName("GET /api/v1/users/{userId}: 본인 마이페이지 정보를 반환한다")
    void getUserInfoSuccess() throws Exception {
        LocalDateTime startAt = LocalDateTime.of(2026, 5, 13, 19, 30);
        Instant requestedAt = Instant.parse("2026-05-12T01:00:00Z");
        ResponseMyPageDTO response = new ResponseMyPageDTO(
                List.of(new ResponseMyPageDTO.ReservationGroupItem(
                        10L,
                        "CONFIRMED",
                        "테스트 공연",
                        "테스트홀",
                        startAt,
                        List.of(
                                new ResponseMyPageDTO.SeatItem("A-1", "VIP"),
                                new ResponseMyPageDTO.SeatItem("A-2", "VIP")
                        )
                )),
                List.of(new ResponseMyPageDTO.PaymentItem(
                        10L,
                        100L,
                        "APPROVED",
                        200000,
                        220000,
                        "CARD",
                        requestedAt,
                        List.of(
                                new ResponseMyPageDTO.SeatItem("A-1", "VIP"),
                                new ResponseMyPageDTO.SeatItem("A-2", "VIP")
                        )
                ))
        );
        when(myPageQueryService.getUserInfo(1L, 1L)).thenReturn(response);
        SecurityContextHolder.getContext().setAuthentication(authenticationPrincipal(1L));

        mockMvc.perform(get("/api/v1/users/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservations[0].reservationGroupId").value(10L))
                .andExpect(jsonPath("$.reservations[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$.reservations[0].seats[0].seatNumber").value("A-1"))
                .andExpect(jsonPath("$.payments[0].reservationGroupId").value(10L))
                .andExpect(jsonPath("$.payments[0].paymentId").value(100L))
                .andExpect(jsonPath("$.payments[0].status").value("APPROVED"))
                .andExpect(jsonPath("$.payments[0].amount").value(200000))
                .andExpect(jsonPath("$.payments[0].totalAmount").value(220000))
                .andExpect(jsonPath("$.payments[0].seats[1].seatNumber").value("A-2"));

        verify(myPageQueryService).getUserInfo(1L, 1L);
    }

    @Test
    @DisplayName("GET /api/v1/users/{userId}: 다른 사용자 조회는 결제 쪽과 같은 403(FORBIDDEN)으로 반환한다")
    void getUserInfoForbiddenOtherUser() throws Exception {
        when(myPageQueryService.getUserInfo(2L, 1L))
                .thenThrow(new ForbiddenAccessException("잘못된 접근 입니다."));
        SecurityContextHolder.getContext().setAuthentication(authenticationPrincipal(1L));

        mockMvc.perform(get("/api/v1/users/2"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("잘못된 접근 입니다."));

        verify(myPageQueryService).getUserInfo(2L, 1L);
    }

    private UsernamePasswordAuthenticationToken authenticationPrincipal(Long userId) {
        List<GrantedAuthority> authorities = List.of(
                new SimpleGrantedAuthority("ROLE_USER")
        );
        return new UsernamePasswordAuthenticationToken(
                userId,
                null,
                authorities
        );
    }
}
