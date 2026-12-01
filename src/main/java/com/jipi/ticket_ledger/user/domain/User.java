package com.jipi.ticket_ledger.user.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Objects;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "users")
public class User {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 100)
    private String email;

    @Column(nullable = false, length = 225)
    private String password;

    @Column(nullable = false, length = 50)
    private String name;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = true)
    private Instant updatedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private UserStatus status;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private UserRole role;


    public User(String email, String password, String name, Instant createdAt) {
        this.email = normalizeEmail(email);
        this.password = password;
        this.name = name;
        this.createdAt = createdAt;
        this.status = UserStatus.ACTIVE;
        this.role = UserRole.ROLE_USER;
    }

    public User(String email, String password, String name, LocalDateTime createdAt) {
        this(email, password, name, createdAt.atZone(ZoneId.systemDefault()).toInstant());
    }

    // 이메일은 대소문자를 구분하지 않는다. 저장·조회 모든 진입점이 이 규칙으로 맞춘다(DB CHECK users_email_lowercase_check).
    public static String normalizeEmail(String email) {
        Objects.requireNonNull(email, "이메일은 필수입니다.");
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
