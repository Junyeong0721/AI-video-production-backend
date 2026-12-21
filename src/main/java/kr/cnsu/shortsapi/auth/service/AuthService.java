package kr.cnsu.shortsapi.auth.service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.auth.dto.ChangePasswordRequestDto;
import kr.cnsu.shortsapi.auth.dto.LoginRequestDto;
import kr.cnsu.shortsapi.auth.dto.LoginResponseDto;
import kr.cnsu.shortsapi.auth.dto.UserSummaryResponseDto;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * S01 인증·계정 보안 업무 규칙을 총괄하는 핵심 서비스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>호출 측: {@link kr.cnsu.shortsapi.auth.controller.AuthController} (프론트엔드 S01 로그인·비밀번호 변경·초기화 요청)</li>
 *   <li>의존 서비스: {@link JwtTokenService}(JWT 발급), {@link TokenRevocationService}(타 세션 토큰 무효화),
 *       {@link NotificationService}(관리자 초기화 요청 알림), {@link AuditLogService}(잠금/해제/비밀번호 변경 감사 로그)</li>
 *   <li>DB 테이블: {@code users} ({@link UserRepository} — 동시성 제어를 위해 비관적 쓰기 락 사용)</li>
 * </ul>
 *
 * <p>핵심 보안 규칙 및 불변식:
 * <ul>
 *   <li>무차별 대입 방어: 5회 연속 로그인 실패 시 계정을 자동 잠금({@code 423 ACCOUNT_LOCKED})하며,
 *       {@code app.security.lockout-minutes}(기본 15분) 경과 후 다음 로그인 시 자동으로 잠금을 해제합니다.</li>
 *   <li>계정 열거 및 타이밍 공격 방어: 없는 이메일·잠긴 계정·비활성 계정 모두 동일한 BCrypt 검증 비용({@code dummyPasswordHash})을
 *       소모하고, 없는 계정과 틀린 비밀번호에는 완전히 동일한 오류 문구를 반환합니다.</li>
 *   <li>비밀번호 정책: 프론트엔드 유효성 검사와 동일하게 8자 이상, UTF-8 72바이트 이하(BCrypt 한계),
 *       공백 금지, 영문 + 숫자/특수문자 조합, 기존 비밀번호와 상이해야 합니다.</li>
 *   <li>초기화 요청 폭주 방어: 동일 사용자에 대한 관리자 알림은 15분(900초) 쿨다운을 원자적으로 적용하며,
 *       비활성 계정이나 존재하지 않는 이메일에도 항상 성공(204)으로 응답합니다.</li>
 * </ul>
 */
@Service
public class AuthService {

    // ==========================================================================
    // 1. 보안 정책 상수 및 의존성
    // ==========================================================================

    /** 자동 계정 잠금이 발동하는 연속 로그인 실패 허용 상한 */
    public static final int MAX_FAILED_ATTEMPTS = 5;
    /** Spring Security BCrypt 구현이 허용하는 평문 비밀번호 최대 UTF-8 바이트 수 */
    private static final int MAX_BCRYPT_PASSWORD_BYTES = 72;

    private static final Pattern HAS_LETTER = Pattern.compile("[A-Za-z]");
    private static final Pattern HAS_DIGIT_OR_SPECIAL = Pattern.compile("[0-9]|[^A-Za-z0-9\\s]");
    private static final Pattern HAS_WHITESPACE = Pattern.compile("\\s");
    /** 동일 사용자의 비밀번호 초기화 요청 알림 재발송 방지 간격(초, 15분) */
    private static final long RESET_COOLDOWN_SECONDS = 900L;
    /** 쿨다운 맵의 무제한 메모리 증가를 막기 위한 만료 엔트리 정리 임계치 */
    private static final int MAX_COOLDOWN_ENTRIES = 2_000;

    /** 사용자 ID별 비밀번호 초기화 요청 쿨다운 종료 시각 캐시 (인메모리 원자 제어) */
    private final java.util.Map<Long, Instant> resetRequestCooldowns = new java.util.concurrent.ConcurrentHashMap<>();

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final NotificationService notificationService;
    private final AuditLogService auditLogService;
    private final TokenRevocationService tokenRevocationService;
    /** 5회 실패 시 적용되는 자동 잠금 지속 시간 (최소 1분 보장) */
    private final Duration lockoutDuration;
    /** 없는 이메일·잠김·비활성 계정 로그인 시도 때도 BCrypt 연산 시간을 균일하게 맞추기 위한 더미 해시 */
    private final String dummyPasswordHash;

    /**
     * 인증 서비스 의존성과 잠금 정책·타이밍 균일화용 더미 BCrypt 해시를 초기화합니다.
     *
     * @param lockoutMinutes {@code app.security.lockout-minutes} 설정값(기본 15분, 최소 1분으로 보정)
     */
    public AuthService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtTokenService jwtTokenService,
            NotificationService notificationService,
            AuditLogService auditLogService,
            TokenRevocationService tokenRevocationService,
            @Value("${app.security.lockout-minutes:15}") long lockoutMinutes
    ) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
        this.notificationService = notificationService;
        this.auditLogService = auditLogService;
        this.tokenRevocationService = tokenRevocationService;
        this.lockoutDuration = Duration.ofMinutes(Math.max(1L, lockoutMinutes));
        // 기동 시 1회 생성해 두어 매 요청마다 인코딩 비용을 중복 지출하지 않고 비교(matches) 비용만 일치시킴
        this.dummyPasswordHash = passwordEncoder.encode("timing-equalizer-not-a-real-password");
    }

    // ==========================================================================
    // 2. 로그인 및 세션 조회 (/login, /me)
    // ==========================================================================

    /**
     * 교내 이메일과 비밀번호를 검증하고 JWT 액세스 토큰을 발급합니다.
     *
     * <p>트랜잭션 주의: 비밀번호 불일치로 {@link ApiException}을 던지더라도 증가된 실패 횟수({@code failed_login_count})와
     * 자동 잠금 상태·감사 로그가 DB에 커밋되어야 하므로 {@code noRollbackFor = ApiException.class}를 명시합니다.
     *
     * @param request 로그인 요청(이메일, 비밀번호, 로그인 유지 여부)
     * @return 사용자 요약 정보와 서명된 JWT 액세스 토큰
     */
    @Transactional(noRollbackFor = ApiException.class)
    public LoginResponseDto login(LoginRequestDto request) {
        String email = normalizeEmail(request.email());
        // 동시 로그인 시도로 5회 실패 잠금을 우회하지 못하도록 사용자 행에 비관적 쓰기 락(FOR UPDATE) 적용
        User user = userRepository.findForUpdateByEmailIgnoreCase(email).orElse(null);

        if (user == null) {
            // 계정 미존재 시 즉시 반환하면 응답 시간 차이로 이메일 존재 여부가 드러나므로 더미 해시와 비교 수행
            safeMatches(request.password(), dummyPasswordHash);
            throw invalidCredentials();
        }
        Instant now = Instant.now();
        // 자동 잠금 해제 시각이 지났다면 이 시점에 상태를 ACTIVE로 복구하고 감사 로그를 남김
        if (user.releaseExpiredLock(now)) {
            auditLogService.recordSystem("계정 자동 잠금 해제 (잠금 시간 경과)",
                    user.getName() + " (" + user.getEmail() + ")");
        }
        if (user.getStatus() == UserStatus.LOCKED) {
            // 잠긴 계정 역시 응답 시간 편차를 줄이기 위해 더미 BCrypt 비교 후 423 응답
            safeMatches(request.password(), dummyPasswordHash);
            throw new ApiException(HttpStatus.LOCKED, "ACCOUNT_LOCKED", lockedMessage(user, now));
        }
        if (user.getStatus() == UserStatus.INACTIVE) {
            safeMatches(request.password(), dummyPasswordHash);
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_INACTIVE",
                    "사용이 중지된 계정입니다. 입학홍보처 관리자에게 문의해 주세요.");
        }
        if (!safeMatches(request.password(), user.getPasswordHash())) {
            boolean lockedNow = user.recordLoginFailure(MAX_FAILED_ATTEMPTS, now.plus(lockoutDuration));
            if (lockedNow) {
                auditLogService.recordSystem("계정 자동 잠금 (로그인 " + MAX_FAILED_ATTEMPTS + "회 실패, "
                                + lockoutDuration.toMinutes() + "분)",
                        user.getName() + " (" + user.getEmail() + ")");
                throw new ApiException(HttpStatus.LOCKED, "ACCOUNT_LOCKED",
                        "로그인에 5회 연속 실패하여 계정이 " + lockoutDuration.toMinutes()
                                + "분 동안 잠겼습니다. 잠시 후 다시 시도하거나 관리자에게 잠금 해제를 요청해 주세요.");
            }
            throw invalidCredentials();
        }

        user.recordLoginSuccess(now);
        // remember 미지정(null) 시 안전 기본값(세션 12시간 TTL) 적용 (v2.28)
        boolean remember = Boolean.TRUE.equals(request.remember());
        String accessToken = jwtTokenService.issue(user, remember);
        return new LoginResponseDto(UserSummaryResponseDto.from(user), accessToken);
    }

    /** 잠긴 계정의 유형(관리자 수동 잠금 vs 시간제 자동 잠금)에 따라 남은 분을 올림 계산해 안내 문구를 생성합니다. */
    private static String lockedMessage(User user, Instant now) {
        if (user.getLockedUntil() == null) {
            return "잠긴 계정입니다. 입학홍보처 관리자에게 잠금 해제를 요청해 주세요.";
        }
        // 남은 시간이 1~59초일 때도 "0분 뒤"가 아니라 "약 1분 뒤"로 안내되도록 올림 처리
        long minutes = Math.max(1L, (Duration.between(now, user.getLockedUntil()).getSeconds() + 59) / 60);
        return "5회 실패로 잠긴 계정입니다. 약 " + minutes
                + "분 뒤 다시 시도하거나 입학홍보처 관리자에게 잠금 해제를 요청해 주세요.";
    }

    /**
     * 현재 인증된 활성 사용자의 최신 프로필 요약을 조회합니다.
     *
     * @param userId JWT {@code sub}에서 추출한 사용자 ID
     * @return 최신 DB 기준 사용자 요약 DTO
     */
    @Transactional(readOnly = true)
    public UserSummaryResponseDto me(Long userId) {
        return UserSummaryResponseDto.from(loadActiveUser(userId));
    }

    // ==========================================================================
    // 3. 비밀번호 변경 및 타 세션 토큰 무효화 (/change-password)
    // ==========================================================================

    /**
     * 현재 토큰 예외 없이(테스트·내부 호출용) 비밀번호를 변경하고 해당 사용자의 모든 이전 토큰을 무효화합니다.
     *
     * @param userId  대상 사용자 ID
     * @param request 현재 비밀번호와 새 비밀번호 요청 DTO
     */
    @Transactional
    public void changePassword(Long userId, ChangePasswordRequestDto request) {
        changePassword(userId, request, null);
    }

    /**
     * 본인 확인 후 비밀번호를 변경하고, 현재 세션을 제외한 기존 모든 세션 JWT를 즉시 폐기합니다.
     *
     * @param userId          대상 사용자 ID
     * @param request         현재 비밀번호와 새 비밀번호 요청 DTO
     * @param currentRawToken 현재 요청의 원문 JWT (null이 아니면 이 토큰만 폐기 예외로 유지)
     */
    @Transactional
    public void changePassword(Long userId, ChangePasswordRequestDto request, String currentRawToken) {
        // 관리자 resetPassword()/동시 로그인과 직렬화하기 위해 행 락 확보 후 만료 잠금 정리 및 변경·폐기 (v2.24)
        User user = userRepository.findForUpdateById(userId).orElse(null);
        if (user != null) {
            user.releaseExpiredLock(Instant.now());
        }
        if (user == null || !user.isActive()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                    "로그인이 필요합니다.");
        }

        if (!safeMatches(request.currentPassword(), user.getPasswordHash())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURRENT_PASSWORD",
                    "현재 비밀번호가 올바르지 않습니다.");
        }
        String newPassword = request.newPassword();
        if (newPassword.length() < 8) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEAK_PASSWORD",
                    "새 비밀번호는 8자 이상으로 입력해 주세요.");
        }
        // Spring Security 7 BCryptPasswordEncoder 72바이트 상한 초과 시 HTTP 500 대신 명확한 400 반환 (QA14 P1-3)
        if (newPassword.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_PASSWORD_BYTES) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PASSWORD_TOO_LONG",
                    "새 비밀번호는 영문 최대 72자(한글 포함 시 UTF-8 72바이트) 이하로 입력해 주세요.");
        }
        if (HAS_WHITESPACE.matcher(newPassword).find()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEAK_PASSWORD",
                    "비밀번호에는 공백을 포함할 수 없습니다.");
        }
        if (!HAS_LETTER.matcher(newPassword).find() || !HAS_DIGIT_OR_SPECIAL.matcher(newPassword).find()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEAK_PASSWORD",
                    "영문과 숫자 또는 특수문자를 함께 포함해 주세요.");
        }
        if (newPassword.equals(request.currentPassword())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SAME_AS_CURRENT_PASSWORD",
                    "기존 비밀번호와 다른 새 비밀번호를 입력해 주세요.");
        }

        user.changePassword(passwordEncoder.encode(newPassword));
        // 이어지는 JdbcTemplate 기반 토큰 폐기 UPDATE가 동일 행을 갱신하기 전에 JPA 변경분을 먼저 반영
        userRepository.flush();
        // 현재 호출 세션 외 이전에 발급된 모든 타 세션 토큰을 즉시 무효화
        tokenRevocationService.revokeOtherTokensForUser(user.getId(), currentRawToken);
        auditLogService.record(user.getId(), user.getName(), "비밀번호 변경",
                user.getName() + " (" + user.getEmail() + ")");
    }

    // ==========================================================================
    // 4. 비밀번호 초기화 요청 및 관리자 알림 (/password-reset-request)
    // ==========================================================================

    /**
     * 비밀번호 초기화 요청을 접수해 관리자(ADMIN)에게 알림을 전송합니다.
     *
     * <p>계정 존재 여부·비활성 상태·쿨다운 적용 여부와 무관하게 예외를 던지지 않고 조용히 종료하여
     * 외부 공격자가 유효한 교내 이메일을 추측할 수 없도록 보호합니다.
     *
     * @param rawEmail 사용자가 입력한 교내 이메일
     */
    @Transactional
    public void requestPasswordReset(String rawEmail) {
        String email = normalizeEmail(rawEmail);
        Instant now = Instant.now();
        // 쿨다운 캐시가 상한에 도달하면 이미 만료된 항목만 청소해 메모리 누수를 방지
        if (resetRequestCooldowns.size() >= MAX_COOLDOWN_ENTRIES) {
            resetRequestCooldowns.entrySet().removeIf(e -> now.isAfter(e.getValue()));
        }
        userRepository.findByEmailIgnoreCase(email).ifPresent(user -> {
            // 비활성화(퇴직·중지) 계정은 관리자 초기화 알림 대상에서 제외 (응답은 동일하게 204 유지 — v2.28)
            if (user.getStatus() == UserStatus.INACTIVE) {
                return;
            }
            Instant nextUntil = now.plusSeconds(RESET_COOLDOWN_SECONDS);
            // ConcurrentHashMap.compute로 동시 비밀번호 초기화 알림 폭주 레이스 원자 차단 (QA10 P3-5)
            boolean[] allowed = { false };
            resetRequestCooldowns.compute(user.getId(), (k, existingUntil) -> {
                if (existingUntil != null && now.isBefore(existingUntil)) {
                    return existingUntil;
                }
                allowed[0] = true;
                return nextUntil;
            });
            if (!allowed[0]) {
                return;
            }
            // DB 알림 INSERT 트랜잭션이 롤백되면 방금 선점한 쿨다운도 되돌려 정상 재시도를 허용
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                Long uid = user.getId();
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) {
                            resetRequestCooldowns.remove(uid, nextUntil);
                        }
                    }
                });
            }
            notificationService.notifyRoles(
                    List.of(UserRole.ADMIN),
                    "[비밀번호 초기화 요청] " + user.getName() + " (" + user.getDept() + ", " + user.getEmail() + ")",
                    "/admin/settings");
        });
    }

    // ==========================================================================
    // 5. 내부 보안·조회 헬퍼
    // ==========================================================================

    /**
     * BCrypt 72바이트 상한 초과 입력에서도 예외(500) 대신 일정한 검증 시간을 소모하며 안전하게 false를 반환합니다.
     */
    private boolean safeMatches(String rawPassword, String encodedHash) {
        if (rawPassword == null || rawPassword.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_PASSWORD_BYTES) {
            // 초장문 비밀번호를 즉시 거절하지 않고 더미 비교를 수행해 타이밍 편차와 BCrypt IllegalArgumentException을 동시 차단
            passwordEncoder.matches("bcrypt-length-guard-dummy", dummyPasswordHash);
            return false;
        }
        return passwordEncoder.matches(rawPassword, encodedHash);
    }

    /** 활성(또는 자동 잠금이 이미 만료된) 사용자를 로드하고, 없거나 비활성이면 401을 던집니다. */
    private User loadActiveUser(Long userId) {
        return userRepository.findById(userId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    /** 계정 미존재와 비밀번호 불일치에 공통으로 사용하는 401 예외를 생성합니다. */
    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS",
                "교내 이메일 또는 비밀번호가 올바르지 않습니다. (5회 연속 실패 시 보안상 자동 잠금됩니다)");
    }

    /** 이메일 비교 일관성을 위해 공백을 제거하고 로케일 중립 소문자로 정규화합니다. */
    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}
