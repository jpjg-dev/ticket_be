package com.jipi.ticket_ledger.auth.presentation;

import com.jipi.ticket_ledger.auth.application.AuthService;
import com.jipi.ticket_ledger.auth.application.AuthTokens;
import com.jipi.ticket_ledger.auth.infrastructure.AuthCookieProvider;
import com.jipi.ticket_ledger.auth.infrastructure.JwtTokenProvider;
import com.jipi.ticket_ledger.global.exception.AuthUnauthorizedException;
import com.jipi.ticket_ledger.global.security.CsrfOriginFilter;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 인증 쿠키 속성 계약(#93 S2). access 는 __Host- 접두라 Path=/·Secure 필수, refresh 는 FE BFF 계약상 Path=/api/auth.
@WebMvcTest(controllers = AuthController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(AuthCookieProvider.class)
class AuthControllerCookieTest {

    private static final String ACCESS = "__Host-access_token";
    private static final String REFRESH = "refresh_token";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private CsrfOriginFilter csrfOriginFilter;

    @MockitoBean
    private UserRepository userRepository;

    @Test
    @DisplayName("login: access(Path=/, 300초)·refresh(Path=/api/auth, 86400초) 쿠키를 HttpOnly·Secure·SameSite=Lax 로 내린다")
    void loginSetsBothCookiesWithSecureAttributes() throws Exception {
        when(authService.login("user@test.com", "pw")).thenReturn(new AuthTokens("access-1", "refresh-1"));

        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"user@test.com\",\"password\":\"pw\"}"))
                .andExpect(status().isOk())
                .andReturn();

        assertCookie(result, ACCESS, "access-1", "/", 300);
        assertCookie(result, REFRESH, "refresh-1", "/api/auth", 86400);
    }

    @Test
    @DisplayName("reissue: 새 토큰으로 두 쿠키를 같은 속성으로 다시 내린다")
    void reissueSetsBothCookiesWithSecureAttributes() throws Exception {
        when(authService.reissue("old-refresh")).thenReturn(new AuthTokens("access-2", "refresh-2"));

        MvcResult result = mockMvc.perform(post("/api/v1/auth/reissue").cookie(new Cookie(REFRESH, "old-refresh")))
                .andExpect(status().isOk())
                .andReturn();

        assertCookie(result, ACCESS, "access-2", "/", 300);
        assertCookie(result, REFRESH, "refresh-2", "/api/auth", 86400);
    }

    @Test
    @DisplayName("reissue 실패는 401 이고 쿠키를 내리지 않는다")
    void reissueFailureReturns401WithoutCookies() throws Exception {
        when(authService.reissue("bad")).thenThrow(new AuthUnauthorizedException());

        MvcResult result = mockMvc.perform(post("/api/v1/auth/reissue").cookie(new Cookie(REFRESH, "bad")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"))
                .andReturn();

        assertEquals(List.of(), result.getResponse().getHeaders(HttpHeaders.SET_COOKIE));
    }

    @Test
    @DisplayName("logout: 생성 때와 같은 Path 로 Max-Age=0 삭제 쿠키를 내린다(Path 가 다르면 브라우저가 지우지 않는다)")
    void logoutDeletesBothCookiesOnTheirOwnPaths() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/logout").cookie(new Cookie(REFRESH, "refresh-1")))
                .andExpect(status().isOk())
                .andReturn();

        assertCookie(result, ACCESS, "", "/", 0);
        assertCookie(result, REFRESH, "", "/api/auth", 0);
    }

    private static void assertCookie(MvcResult result, String name, String value, String path, long maxAgeSeconds) {
        List<String> cookies = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        String cookie = cookies.stream().filter(header -> header.startsWith(name + "=")).findFirst()
                .orElseThrow(() -> new AssertionError(name + " 쿠키가 없다: " + cookies));
        Set<String> attributes = Arrays.stream(cookie.split(";\\s*")).collect(Collectors.toSet());

        assertTrue(attributes.contains(name + "=" + value), cookie);
        assertTrue(attributes.contains("Path=" + path), cookie);
        assertTrue(attributes.contains("Max-Age=" + maxAgeSeconds), cookie);
        assertTrue(attributes.contains("HttpOnly"), cookie);
        assertTrue(attributes.contains("Secure"), cookie);
        assertTrue(attributes.contains("SameSite=Lax"), cookie);
    }
}
