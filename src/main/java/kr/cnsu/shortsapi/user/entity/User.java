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
 * 교내 AI 홍보영상 포털 사용자 JPA 엔티티({@code users} 테이블, {@code V1__init.sql}).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>화면: S01 로그인·비밀번호 변경, S08 관리자 사용자·권한 관리</li>
 *   <li>서비스: {@link kr.cnsu.shortsapi.auth.service.AuthService}, 관리자 사용자 서비스, {@link kr.cnsu.shortsapi.notification.service.NotificationService}, {@link kr.cnsu.shortsapi.trigger.scheduler.AutoTriggerScheduler}</li>
 *   <li>DB 참고: V4 마이그레이션으로 추가된 토큰 폐기 컬럼({@code tokens_revoked_before_ms}, {@code token_exempt_digest})은
 *       JPA가 덮어쓰지 않도록 의도적으로 엔티티에 매핑하지 않고 {@code TokenRevocationService}가 {@code JdbcTemplate}으로 직접 관리합니다.</li>
 * </ul>
 *
 * <p>계정 상태·잠금 불변식:
 * <ul>
 *   <li>로그인 5회 연속 실패 시 {@code status=LOCKED}와 함께 {@code lockedUntil}(자동 해제 시각)이 설정됩니다.</li>
 *   <li>관리자 수동 잠금은 {@code lockedUntil == null}로 구분되며, 시간이 지나도 {@link #releaseExpiredLock}으로 자동 해제되지 않습니다.</li>
 *   <li>{@link #isActive()}는 {@code ACTIVE}뿐 아니라 자동 잠금 해제 시각이 이미 경과한 계정도 활성으로 판정합니다.</li>
 * </ul>
 */
@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class User {

    // ==========================================================================
    // 1. 엔티티 필드 (users 테이블 컬럼 매핑)
    // ==========================================================================

    /** 사용자 고유 PK */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 사용자 이름 (최대 60자) */
    @Column(nullable = false, length = 60)
    private String name;

    /** 소속 학과 또는 부서명 (최대 80자) */
    @Column(nullable = false, length = 80)
    private String dept;

    /** 로그인 ID로 사용하는 교내 이메일 (항상 소문자 정규화, UNIQUE, 최대 120자) */
    @Column(nullable = false, length = 120, unique = true)
    private String email;

    /** BCrypt로 해시된 비밀번호 (평문 저장 및 API 응답 노출 절대 금지) */
    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    /** 포털 권한 역할 ({@code REQUESTER} / {@code REVIEWER} / {@code ADMIN}) */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private UserRole role;

    /** 계정 상태 ({@code ACTIVE} / {@code LOCKED} / {@code INACTIVE}) */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private UserStatus status;

    /** 연속 로그인 실패 횟수 (로그인 성공·잠금 해제·활성화 시 0으로 초기화) */
    @Column(name = "failed_login_count", nullable = false)
    private int failedLoginCount;

    /** 다음 로그인 후 비밀번호 변경을 강제할지 여부 (신규 임시 비밀번호 발급·초기화 시 {@code true}) */
    @Column(name = "must_change_password", nullable = false)
    private boolean mustChangePassword;

    /** 마지막 로그인 성공 시각 (UTC timestamptz, 미로그인 시 {@code null}) */
    @Column(name = "last_login_at", columnDefinition = "timestamptz")
    private Instant lastLoginAt;

    /** 로그인 연속 실패 자동 잠금 해제 시각 ({@code null}이면 관리자가 직접 풀 때까지 잠금 유지) */
    @Column(name = "locked_until", columnDefinition = "timestamptz")
    private Instant lockedUntil;

    /** 계정 생성 시각 (UTC timestamptz, 수정 불가) */
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "timestamptz")
    private Instant createdAt;

    /** 계정 최종 수정 시각 (UTC timestamptz) */
    @Column(name = "updated_at", nullable = false, columnDefinition = "timestamptz")
    private Instant updatedAt;

    // ==========================================================================
    // 2. 정적 팩토리 및 활성 상태 판별
    // ==========================================================================

    /**
     * 새 사용자 엔티티를 생성합니다. 이메일은 공백 제거 후 소문자로 정규화합니다.
     *
     * @param name               사용자 이름
     * @param dept               소속 부서/학과
     * @param email              교내 이메일
     * @param passwordHash       BCrypt 인코딩된 비밀번호 해시
     * @param role               포털 권한 역할
     * @param status             초기 계정 상태 ({@code LOCKED}이면 실패 횟수를 5로 초기화)
     * @param mustChangePassword 첫 로그인 시 비밀번호 변경 강제 여부
     * @return 영속화 전 {@link User} 인스턴스
     */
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

    /**
     * 현재 시점에 포털 접근이 허용되는 실질적 활성 계정인지 반환합니다.
     * {@code ACTIVE}이거나, 로그인 실패 자동 잠금의 해제 시각({@code lockedUntil})이 이미 지난 경우 {@code true}입니다.
     *
     * @return 활성 상태로 취급할 수 있으면 {@code true}
     */
    public boolean isActive() {
        if (status == UserStatus.ACTIVE) {
            return true;
        }
        // 자동 잠금 해제 시각이 지났다면 별도 쓰기 트랜잭션 전이라도 읽기 API 접근을 정상 허용
        return status == UserStatus.LOCKED
                && lockedUntil != null
                && !Instant.now().isBefore(lockedUntil);
    }

    // ==========================================================================
    // 3. 로그인 성공·실패 및 잠금 생명주기 도메인 메서드
    // ==========================================================================

    /**
     * 로그인 성공을 기록합니다. 연속 실패 횟수를 0으로 초기화하고 마지막 로그인 시각을 갱신합니다.
     *
     * @param now 로그인 성공 시각 (UTC)
     */
    public void recordLoginSuccess(Instant now) {
        this.failedLoginCount = 0;
        this.lastLoginAt = now;
    }

    /**
     * 로그인 실패 횟수를 1 증가시키고, 허용 상한에 도달하면 계정을 시간제 자동 잠금 상태로 전환합니다.
     *
     * @param maxFailedAttempts 자동 잠금이 발동하는 실패 횟수 상한 (기본 5회)
     * @param lockedUntil       자동 잠금이 풀리는 미래 시각
     * @return 이번 실패로 계정이 잠겼으면 {@code true}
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
     * 로그인 실패로 자동 잠긴 계정의 해제 시각({@code lockedUntil})이 지났으면 잠금을 해제하고 실패 횟수를 초기화합니다.
     * 관리자가 수동으로 잠근 계정({@code lockedUntil == null})은 시간이 지나도 풀지 않습니다.
     *
     * @param now 현재 기준 시각
     * @return 이번에 실제로 잠금이 해제되었으면 {@code true}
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

    // ==========================================================================
    // 4. 비밀번호 및 관리자 계정 관리 도메인 메서드
    // ==========================================================================

    /**
     * 본인이 비밀번호를 변경했을 때 호출합니다. 새 해시를 저장하고 강제 변경 플래그를 해제합니다.
     *
     * @param newPasswordHash BCrypt 인코딩된 새 비밀번호 해시
     */
    public void changePassword(String newPasswordHash) {
        this.passwordHash = newPasswordHash;
        this.mustChangePassword = false;
    }

    /**
     * 관리자가 사용자의 이름·소속·권한 역할을 수정합니다.
     *
     * @param name 새 이름
     * @param dept 새 소속 부서/학과
     * @param role 새 포털 권한 역할
     */
    public void updateProfile(String name, String dept, UserRole role) {
        this.name = name;
        this.dept = dept;
        this.role = role;
    }

    /**
     * 관리자가 계정 상태를 전환(예: 활성/비활성/수동 잠금)합니다.
     * {@code lockedUntil}을 항상 초기화해 수동 상태 전환이 이전 자동 잠금 타이머와 섞이지 않도록 하며,
     * 활성화 시 실패 횟수도 0으로 리셋합니다.
     *
     * @param newStatus 변경할 계정 상태
     */
    public void changeStatus(UserStatus newStatus) {
        if (newStatus == UserStatus.ACTIVE) {
            this.failedLoginCount = 0;
        }
        // 수동으로 LOCKED 지정 시 lockedUntil=null(무기한 수동 잠금), ACTIVE/INACTIVE 전환 시에도 잔여 타이머 정리
        this.lockedUntil = null;
        this.status = newStatus;
    }

    /**
     * 관리자가 계정의 로그인 실패 잠금을 즉시 해제하고 실패 횟수를 초기화합니다.
     */
    public void unlock() {
        this.failedLoginCount = 0;
        this.lockedUntil = null;
        if (this.status == UserStatus.LOCKED) {
            this.status = UserStatus.ACTIVE;
        }
    }

    /**
     * 관리자가 임시 비밀번호를 발급하여 비밀번호를 초기화합니다.
     * 다음 로그인 시 본인 비밀번호 변경을 강제({@code mustChangePassword = true})하고, 잠금 상태였다면 함께 해제합니다.
     *
     * @param temporaryPasswordHash BCrypt 인코딩된 임시 비밀번호 해시
     */
    public void resetPassword(String temporaryPasswordHash) {
        this.passwordHash = temporaryPasswordHash;
        this.mustChangePassword = true;
        unlock();
    }

    // ==========================================================================
    // 5. JPA 생명주기 콜백
    // ==========================================================================

    /** 최초 INSERT 직전 생성·수정 시각을 현재 UTC 시각으로 설정합니다. */
    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** UPDATE 직전 최종 수정 시각을 현재 UTC 시각으로 갱신합니다. */
    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }
}
