package kr.cnsu.shortsapi.user.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Locale;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 교내 포털 사용자 (V1__init.sql의 users 테이블).
 */
@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 60)
    private String name;

    @Column(nullable = false, length = 80)
    private String dept;

    @Column(nullable = false, length = 120, unique = true)
    private String email;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private UserRole role;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private UserStatus status;

    @Column(name = "failed_login_count", nullable = false)
    private int failedLoginCount;

    @Column(name = "must_change_password", nullable = false)
    private boolean mustChangePassword;

    @Column(name = "last_login_at", columnDefinition = "timestamptz")
    private Instant lastLoginAt;

    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, columnDefinition = "timestamptz")
    private Instant updatedAt;

    public static User create(
            String name,
            String dept,
            String email,
            String passwordHash,
            UserRole role,
            UserStatus status,
            boolean mustChangePassword
    ) {
        User user = new User();
        user.name = name;
        user.dept = dept;
        user.email = email.trim().toLowerCase(Locale.ROOT);
        user.passwordHash = passwordHash;
        user.role = role;
        user.status = status;
        user.failedLoginCount = status == UserStatus.LOCKED ? 5 : 0;
        user.mustChangePassword = mustChangePassword;
        return user;
    }

    public boolean isActive() {
        return status == UserStatus.ACTIVE;
    }

    /** 로그인 성공: 실패 횟수 초기화, 마지막 로그인 시각 기록 */
    public void recordLoginSuccess(Instant now) {
        this.failedLoginCount = 0;
        this.lastLoginAt = now;
    }

    /**
     * 로그인 실패: 실패 횟수를 올리고, 상한에 닿으면 계정을 잠급니다.
     *
     * @return 이번 실패로 계정이 잠겼으면 true
     */
    public boolean recordLoginFailure(int maxFailedAttempts) {
        this.failedLoginCount++;
        if (this.failedLoginCount >= maxFailedAttempts) {
            this.status = UserStatus.LOCKED;
            return true;
        }
        return false;
    }

    /** 본인이 비밀번호를 바꾼 경우: 강제 변경 플래그 해제 */
    public void changePassword(String newPasswordHash) {
        this.passwordHash = newPasswordHash;
        this.mustChangePassword = false;
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }
}
