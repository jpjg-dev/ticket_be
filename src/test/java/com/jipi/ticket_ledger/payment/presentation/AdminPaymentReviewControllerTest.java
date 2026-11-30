package com.jipi.ticket_ledger.payment.presentation;

import com.jipi.ticket_ledger.auth.infrastructure.JwtAuthenticationFilter;
import com.jipi.ticket_ledger.auth.infrastructure.JwtTokenProvider;
import com.jipi.ticket_ledger.global.config.SecurityConfig;
import com.jipi.ticket_ledger.global.observability.JdbcBorrowerRoleContext;
import com.jipi.ticket_ledger.global.security.CsrfOriginFilter;
import com.jipi.ticket_ledger.payment.application.review.PaymentManualResolution;
import com.jipi.ticket_ledger.payment.application.review.PaymentReviewAdminService;
import com.jipi.ticket_ledger.payment.application.review.PaymentReviewItem;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AdminPaymentReviewController.class)
@AutoConfigureMockMvc
@Import({SecurityConfig.class, CsrfOriginFilter.class, JwtAuthenticationFilter.class})
@TestPropertySource(properties = "security.csrf-origin.allowed-origins[0]=http://localhost:3000")
class AdminPaymentReviewControllerTest {

    private static final String ORIGIN = "http://localhost:3000";
    private static final String LIST_PATH = "/api/v1/admin/payments/reviews";
    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PaymentReviewAdminService paymentReviewAdminService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private JdbcBorrowerRoleContext borrowerRoleContext;

    @Test
    void anonymousListIsUnauthorized() throws Exception {
        mockMvc.perform(get(LIST_PATH).header("Origin", ORIGIN))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(roles = "USER")
    void userListIsForbidden() throws Exception {
        mockMvc.perform(get(LIST_PATH).header("Origin", ORIGIN))
                .andExpect(status().isForbidden());
        verifyNoInteractions(paymentReviewAdminService);
    }

    @Test
    @WithMockUser(roles = "USER")
    void userResolveIsForbidden() throws Exception {
        mockMvc.perform(resolve(10L, "{\"reason\":\"pg checked\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(paymentReviewAdminService);
    }

    @Test
    void adminCanListReviews() throws Exception {
        when(paymentReviewAdminService.findReviews()).thenReturn(List.of(new PaymentReviewItem(
                10L, "order-10", PaymentStatus.CONFIRM_REVIEW, PaymentReviewReason.ORDER_ID_MISMATCH, NOW, 110000)));

        mockMvc.perform(get(LIST_PATH).with(admin()).header("Origin", ORIGIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].paymentId").value(10))
                .andExpect(jsonPath("$[0].orderId").value("order-10"))
                .andExpect(jsonPath("$[0].status").value("CONFIRM_REVIEW"))
                .andExpect(jsonPath("$[0].reviewReason").value("ORDER_ID_MISMATCH"))
                .andExpect(jsonPath("$[0].grayZoneEnteredAt").exists())
                .andExpect(jsonPath("$[0].amount").value(110000));
    }

    @Test
    void adminCanResolve() throws Exception {
        when(paymentReviewAdminService.resolve(10L, 1L, "pg checked")).thenReturn(new PaymentManualResolution(
                10L, PaymentStatus.CONFIRM_REVIEW, PaymentStatus.FAILED, PaymentReviewReason.ORDER_ID_MISMATCH,
                1L, "pg checked", NOW));

        mockMvc.perform(resolve(10L, "{\"reason\":\"pg checked\"}").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(10))
                .andExpect(jsonPath("$.fromStatus").value("CONFIRM_REVIEW"))
                .andExpect(jsonPath("$.toStatus").value("FAILED"))
                .andExpect(jsonPath("$.resolvedAt").exists());
    }

    @Test
    void blankReasonIsBadRequest() throws Exception {
        mockMvc.perform(resolve(10L, "{\"reason\":\" \"}").with(admin()))
                .andExpect(status().isBadRequest());
        mockMvc.perform(resolve(10L, "{}").with(admin()))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(paymentReviewAdminService);
    }

    @Test
    void tooLongReasonIsBadRequest() throws Exception {
        mockMvc.perform(resolve(10L, "{\"reason\":\"" + "a".repeat(201) + "\"}").with(admin()))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(paymentReviewAdminService);
    }

    @Test
    void missingPaymentIsNotFound() throws Exception {
        when(paymentReviewAdminService.resolve(404L, 1L, "pg checked"))
                .thenThrow(new EntityNotFoundException("결제를 찾을 수 없습니다."));

        mockMvc.perform(resolve(404L, "{\"reason\":\"pg checked\"}").with(admin()))
                .andExpect(status().isNotFound());
    }

    @Test
    void alreadyResolvedIsConflict() throws Exception {
        when(paymentReviewAdminService.resolve(10L, 1L, "pg checked"))
                .thenThrow(new IllegalStateException("수동 확인 상태의 결제만 종결할 수 있습니다. status=FAILED"));

        mockMvc.perform(resolve(10L, "{\"reason\":\"pg checked\"}").with(admin()))
                .andExpect(status().isConflict());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder resolve(Long paymentId, String body) {
        return post("/api/v1/admin/payments/" + paymentId + "/resolve")
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private RequestPostProcessor admin() {
        return authentication(new UsernamePasswordAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }
}
