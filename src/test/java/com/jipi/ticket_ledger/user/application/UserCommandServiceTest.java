package com.jipi.ticket_ledger.user.application;

import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserCommandServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    private UserCommandService userCommandService;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        userCommandService = new UserCommandService(userRepository, passwordEncoder, clock);
    }

    @Test
    @DisplayName("signUp: 이메일을 trim·소문자로 정규화해 중복 확인과 저장에 쓴다")
    void signUpNormalizesEmail() {
        when(userRepository.existsByEmail("new.user@test.com")).thenReturn(false);
        when(passwordEncoder.encode("password")).thenReturn("encoded");
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        userCommandService.signUp("  New.User@Test.COM ", "password", "신규");

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        assertEquals("new.user@test.com", saved.getValue().getEmail());
    }

    @Test
    @DisplayName("signUp: 대소문자만 다른 이미 있는 이메일이면 409(IllegalStateException)로 거절한다")
    void signUpRejectsCaseInsensitiveDuplicate() {
        when(userRepository.existsByEmail("user@test.com")).thenReturn(true);

        assertThrows(IllegalStateException.class, () -> userCommandService.signUp("USER@test.com", "password", "중복"));

        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("signUp: 동시 가입으로 사전 확인을 함께 통과해 유니크 위반이 나면 500 대신 409(IllegalStateException)")
    void signUpMapsConcurrentUniqueViolationToConflict() {
        when(userRepository.existsByEmail("race@test.com")).thenReturn(false);
        when(passwordEncoder.encode("password")).thenReturn("encoded");
        when(userRepository.save(any(User.class))).thenThrow(integrityViolation("users_email_key"));

        assertThrows(IllegalStateException.class, () -> userCommandService.signUp("race@test.com", "password", "경합"));
    }

    @Test
    @DisplayName("signUp: 이메일 유니크가 아닌 무결성 위반은 중복 이메일로 바꾸지 않고 그대로 올린다")
    void signUpRethrowsOtherIntegrityViolations() {
        when(userRepository.existsByEmail("other@test.com")).thenReturn(false);
        when(passwordEncoder.encode("password")).thenReturn("encoded");
        DataIntegrityViolationException other = integrityViolation("users_email_lowercase_check");
        when(userRepository.save(any(User.class))).thenThrow(other);

        DataIntegrityViolationException thrown = assertThrows(DataIntegrityViolationException.class,
                () -> userCommandService.signUp("other@test.com", "password", "기타"));
        assertEquals(other, thrown);
    }

    private static DataIntegrityViolationException integrityViolation(String constraintName) {
        return new DataIntegrityViolationException("could not execute statement",
                new ConstraintViolationException("violation", new SQLException("violation", "23505"), constraintName));
    }

    @Test
    @DisplayName("User.normalizeEmail: 앞뒤 공백 제거·소문자(Locale.ROOT)")
    void normalizeEmail() {
        assertEquals("a.b@c.com", User.normalizeEmail("  A.B@C.Com\t"));
        assertThrows(NullPointerException.class, () -> User.normalizeEmail(null));
    }
}
