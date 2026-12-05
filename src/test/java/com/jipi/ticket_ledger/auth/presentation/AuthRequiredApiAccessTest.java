package com.jipi.ticket_ledger.auth.presentation;

import com.jipi.ticket_ledger.auth.infrastructure.AuthCookieNames;
import com.jipi.ticket_ledger.auth.infrastructure.JwtTokenProvider;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.stream.Stream;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 실제 보안 필터 체인 전체로 거부를 검증한다(#93 S1·S3·S4). 다른 컨트롤러 테스트는 addFilters=false 라 인가를 보지 않는다.
@SpringBootTest
@AutoConfigureMockMvc
class AuthRequiredApiAccessTest extends PostgresTestContainerSupport {

    private static final String ALLOWED_ORIGIN = "https://ticketledger.dev";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Value("${jwt.secret}")
    private String jwtSecret;

    @Test
    @DisplayName("인증이 필요한 API는 토큰이 없으면 401을 반환한다")
    void authenticatedEndpoint_requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    static Stream<Arguments> protectedEndpoints() {
        return Stream.of(
                Arguments.of("GET", "/api/v1/users/me"),
                Arguments.of("GET", "/api/v1/users/1"),
                Arguments.of("POST", "/api/v1/reservations"),
                Arguments.of("POST", "/api/v1/queue/admissions"),
                Arguments.of("POST", "/api/v1/payments/confirm"),
                Arguments.of("GET", "/api/v1/payments/1/status"),
                Arguments.of("GET", "/api/v1/admin/feature-flags"),
                Arguments.of("PUT", "/api/v1/admin/feature-flags/queue-mode")
        );
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("protectedEndpoints")
    @DisplayName("보호 URL 은 토큰 없이 401 AUTH_REQUIRED (상태 변경은 허용 Origin 으로 CSRF 를 통과시킨 뒤 인가 단계에서 거부)")
    void protectedEndpointsRejectAnonymous(String method, String url) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), url)
                        .header("Origin", ALLOWED_ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    @Test
    @DisplayName("대조군: 활성 사용자의 유효 access 토큰이면 보호 URL 이 열린다")
    void validAccessTokenOfActiveUserIsAccepted() throws Exception {
        Long userId = saveUser("active");

        mockMvc.perform(get("/api/v1/users/me").cookie(accessCookie(jwtTokenProvider.createAccessToken(userId))))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("만료된 access 토큰은 401")
    void expiredAccessTokenIsRejected() throws Exception {
        Long userId = saveUser("expired");
        String expired = new JwtTokenProvider(jwtSecret, -60_000L, 86_400_000L).createAccessToken(userId);

        assertRejected(expired);
    }

    @Test
    @DisplayName("다른 키로 서명한 위조 토큰은 401")
    void forgedAccessTokenIsRejected() throws Exception {
        Long userId = saveUser("forged");
        String forged = new JwtTokenProvider("another-secret-key-that-is-long-enough-for-hs256!!", 300_000L, 86_400_000L)
                .createAccessToken(userId);

        assertRejected(forged);
    }

    @Test
    @DisplayName("refresh 타입 토큰을 access 쿠키에 넣으면 401")
    void refreshTypeTokenIsRejectedAsAccessToken() throws Exception {
        Long userId = saveUser("refresh-type");

        assertRejected(jwtTokenProvider.createRefreshToken(userId, "jti-refresh-type"));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"DORMANT", "WITHDRAWN"})
    @DisplayName("휴면·탈퇴 사용자의 유효 토큰은 401")
    void inactiveUserTokenIsRejected(String status) throws Exception {
        Long userId = saveUser(status.toLowerCase());
        jdbcTemplate.update("UPDATE users SET status = ? WHERE id = ?", status, userId);

        assertRejected(jwtTokenProvider.createAccessToken(userId));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/v1/unmapped", "/actuator/env", "/internal/anything"})
    @DisplayName("매핑 없는 경로·열지 않은 actuator 는 anyRequest().denyAll() — 무토큰 401, 유효 USER 토큰 403")
    void unmappedPathsAreDenied(String url) throws Exception {
        Long userId = saveUser("unmapped" + Math.abs(url.hashCode()));

        mockMvc.perform(get(url))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(url).cookie(accessCookie(jwtTokenProvider.createAccessToken(userId))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }

    @Test
    @DisplayName("전체 체인: 허용되지 않은 Origin 의 상태 변경 요청은 인가 전에 403(같은 허용 목록의 CORS 필터가 먼저 거부)")
    void fullChainRejectsForeignOrigin() throws Exception {
        mockMvc.perform(put("/api/v1/admin/feature-flags/queue-mode")
                        .header("Origin", "https://ticketledger.dev.attacker.example")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"OFF\",\"expectedVersion\":0}"))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string("Invalid CORS request"));
    }

    @Test
    @DisplayName("전체 체인: Origin 없이 허용되지 않은 Referer 의 상태 변경 요청은 인가 전에 403 CSRF_ORIGIN_DENIED")
    void fullChainRejectsForeignReferer() throws Exception {
        mockMvc.perform(put("/api/v1/admin/feature-flags/queue-mode")
                        .header("Referer", "https://ticketledger.dev.attacker.example/booking")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"OFF\",\"expectedVersion\":0}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_ORIGIN_DENIED"));
    }

    private void assertRejected(String token) throws Exception {
        mockMvc.perform(get("/api/v1/users/me").cookie(accessCookie(token)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    private Long saveUser(String label) {
        return userRepository.save(new User("access-" + label + "-" + System.nanoTime() + "@test.com",
                "encoded-password", "tester", Instant.now())).getId();
    }

    private static Cookie accessCookie(String token) {
        return new Cookie(AuthCookieNames.ACCESS_TOKEN, token);
    }
}
