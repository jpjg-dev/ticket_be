package com.jipi.ticket_ledger.user.application;

import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

@Service
@RequiredArgsConstructor
@Slf4j
public class UserCommandService {

    static final String EMAIL_UNIQUE_CONSTRAINT = "users_email_key";

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;

    @Transactional
    public String signUp(String rawEmail, String password, String name) {
        String email = User.normalizeEmail(rawEmail);
        if (userRepository.existsByEmail(email)) {
            log.warn("event={} email={} reason={}", LogEvents.USER_SIGNUP_REJECT, email, "DUPLICATE_EMAIL");
            throw new IllegalStateException("이미 존재하는 이메일입니다.");
        }
        User user;
        try {
            user = userRepository.save(new User(email, passwordEncoder.encode(password), name, clock.instant()));
        } catch (DataIntegrityViolationException exception) {
            // 같은 이메일 동시 가입: 사전 확인을 함께 통과한 뒤 유니크(users_email_key)에서 갈린다. 그 경우만 409, 다른 위반은 그대로.
            if (!isEmailUniqueViolation(exception)) {
                throw exception;
            }
            log.warn("event={} email={} reason={}", LogEvents.USER_SIGNUP_REJECT, email, "DUPLICATE_EMAIL_RACE");
            throw new IllegalStateException("이미 존재하는 이메일입니다.");
        }
        log.info("event={} userId={} email={} name={}", LogEvents.USER_SIGNUP_SUCCESS, user.getId(), email, name);
        return "회원가입이 완료되었습니다.";
    }

    static boolean isEmailUniqueViolation(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && EMAIL_UNIQUE_CONSTRAINT.equalsIgnoreCase(violation.getConstraintName())) {
                return true;
            }
        }
        return false;
    }
}
