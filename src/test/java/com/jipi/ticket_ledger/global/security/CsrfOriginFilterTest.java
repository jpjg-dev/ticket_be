package com.jipi.ticket_ledger.global.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class CsrfOriginFilterTest {

    private final CsrfOriginFilter filter = new CsrfOriginFilter(
            new CsrfOriginProperties(List.of(
                    "https://ticketledger.dev",
                    "https://www.ticketledger.dev",
                    "http://localhost:3000"
            )),
            new ObjectMapper()
    );

    @Test
    @DisplayName("GET 요청은 Origin 없이도 통과한다")
    void doFilter_safeMethod_skipsOriginCheck() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(200, response.getStatus());
    }

    @Test
    @DisplayName("상태 변경 요청은 허용된 Origin이면 통과한다")
    void doFilter_mutationWithAllowedOrigin_passes() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/reservations");
        request.addHeader("Origin", "https://ticketledger.dev");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(200, response.getStatus());
    }

    @Test
    @DisplayName("Origin이 없으면 허용된 Referer 기준으로 통과한다")
    void doFilter_mutationWithAllowedReferer_passes() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/reservations");
        request.addHeader("Referer", "https://ticketledger.dev/booking");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(200, response.getStatus());
    }

    @Test
    @DisplayName("상태 변경 요청은 허용되지 않은 Origin이면 거부한다")
    void doFilter_mutationWithDeniedOrigin_rejects() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/reservations");
        request.addHeader("Origin", "https://attacker.example");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(403, response.getStatus());
        assertEquals("{\"code\":\"CSRF_ORIGIN_DENIED\",\"message\":\"허용되지 않은 요청 출처입니다.\"}", response.getContentAsString());
    }

    @Test
    @DisplayName("상태 변경 요청은 Origin과 Referer가 모두 없으면 거부한다")
    void doFilter_mutationWithoutOriginAndReferer_rejects() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/reservations");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(403, response.getStatus());
    }

    // 조건 하나만 어긋난 출처. 각각 단독으로 거부돼야 한다(#93 S1).
    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            "Origin, https://ticketledger.dev.attacker.example",
            "Origin, https://attacker.example.ticketledger.dev",
            "Origin, http://ticketledger.dev",
            "Origin, https://ticketledger.dev:8443",
            "Origin, http://localhost:3001",
            "Origin, null",
            "Referer, https://attacker.example/booking",
            "Referer, https://ticketledger.dev.attacker.example/booking",
            "Referer, http://ticketledger.dev/booking",
            "Referer, https://ticketledger.dev:8443/booking"
    })
    @DisplayName("상태 변경 요청은 접두 공격 도메인·거부 Referer·scheme/port 불일치 출처를 거부하고 체인을 진행하지 않는다")
    void doFilter_mutationWithSingleMismatchedSource_rejects(String header, String value)
            throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/api/v1/admin/feature-flags/queue-mode");
        request.addHeader(header, value);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(403, response.getStatus());
        assertNull(filterChain.getRequest());
    }

    @Test
    @DisplayName("Origin 이 거부되면 Referer 가 허용 출처여도 거부한다(Origin 우선)")
    void doFilter_deniedOriginWithAllowedReferer_rejects() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/reservations");
        request.addHeader("Origin", "https://attacker.example");
        request.addHeader("Referer", "https://ticketledger.dev/booking");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(403, response.getStatus());
        assertNull(filterChain.getRequest());
    }

    @Test
    @DisplayName("scheme·host 대소문자와 명시 port 는 정규화해 허용 목록과 비교한다")
    void doFilter_normalizesSchemeHostAndPort() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("DELETE", "/api/v1/reservations/1");
        request.addHeader("Origin", "HTTP://LOCALHOST:3000");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        filter.doFilter(request, response, filterChain);

        assertEquals(200, response.getStatus());
        assertNotNull(filterChain.getRequest());
    }
}
