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

    /** 로그인 연속 실패 자동 잠금 해제 시각 (null이면 관리자가 풀 때까지 잠금 유지) */
    @Column(name = "locked_until", columnDefinition = "timestamptz")
    private Instant lockedUntil;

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
        if (status == UserStatus.ACTIVE) {
            return true;
        }
        return status == UserStatus.LOCKED
                && lockedUntil != null
                && !Instant.now().isBefore(lockedUntil);
    }

    /** 로그인 성공: 실패 횟수 초기화, 마지막 로그인 시각 기록 */
    public void recordLoginSuccess(Instant now) {
        this.failedLoginCount = 0;
        this.lastLoginAt = now;
    }

    /**
     * 로그인 실패: 실패 횟수를 올리고, 상한에 닿으면 계정을 잠급니다.
     *
     * @param lockedUntil 자동 잠금이 풀리는 시각
     * @return 이번 실패로 계정이 잠겼으면 true
     */
    public boolean recordLoginFailure(int maxFailedAttempts, Instant lockedUntil) {
        this.failedLoginCount++;
        if (this.failedLoginCount >= maxFailedAttempts) {
            this.status = UserStatus.LOCKED;
            this.lockedUntil = lockedUntil;
            return true;
        }
        return false;
    }

    /**
     * 로그인 실패로 자동 잠긴 계정이 해제 시각을 지났으면 잠금을 풉니다.
     * 관리자가 직접 잠근 계정(lockedUntil == null)은 풀지 않습니다.
     *
     * @return 이번에 잠금이 풀렸으면 true
     */
    public boolean releaseExpiredLock(Instant now) {
        if (this.status == UserStatus.LOCKED && this.lockedUntil != null && !now.isBefore(this.lockedUntil)) {
            this.status = UserStatus.ACTIVE;
            this.failedLoginCount = 0;
            this.lockedUntil = null;
            return true;
        }
        return false;
    }

    /** 본인이 비밀번호를 바꾼 경우: 강제 변경 플래그 해제 */
    public void changePassword(String newPasswordHash) {
        this.passwordHash = newPasswordHash;
        this.mustChangePassword = false;
    }

    /** 관리자가 이름·소속·역할을 수정 */
    public void updateProfile(String name, String dept, UserRole role) {
        this.name = name;
        this.dept = dept;
        this.role = role;
    }

    /** 관리자가 활성/비활성 전환. 잠긴 계정을 활성화하면 실패 횟수도 초기화합니다. */
    public void changeStatus(UserStatus newStatus) {
        if (newStatus == UserStatus.ACTIVE) {
            this.failedLoginCount = 0;
        }
        this.lockedUntil = null;
        this.status = newStatus;
    }

    /** 관리자가 5회 실패 잠금을 해제 */
    public void unlock() {
        this.failedLoginCount = 0;
        this.lockedUntil = null;
        if (this.status == UserStatus.LOCKED) {
            this.status = UserStatus.ACTIVE;
        }
    }

    /** 관리자가 임시 비밀번호 발급: 다음 로그인 때 비밀번호 변경을 강제하고 잠금도 풉니다. */
    public void resetPassword(String temporaryPasswordHash) {
        this.passwordHash = temporaryPasswordHash;
        this.mustChangePassword = true;
        unlock();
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
