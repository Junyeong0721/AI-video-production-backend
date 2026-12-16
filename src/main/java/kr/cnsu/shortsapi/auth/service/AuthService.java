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
 * S01 로그인 화면 업무 규칙.
 * - 5회 연속 실패 시 계정 잠금 (423 ACCOUNT_LOCKED), 일정 시간(app.security.lockout-minutes, 기본 15분)이 지나면 자동 해제
 * - 없는 계정과 틀린 비밀번호는 같은 문구로 응답 (계정 존재 여부 노출 방지)
 * - 비밀번호 변경 규칙은 프론트 검사와 같음 (8자 이상, 영문 + 숫자/특수문자, 기존과 다름)
 */
@Service
public class AuthService {

    public static final int MAX_FAILED_ATTEMPTS = 5;
    private static final int MAX_BCRYPT_PASSWORD_BYTES = 72;

    private static final Pattern HAS_LETTER = Pattern.compile("[A-Za-z]");
    private static final Pattern HAS_DIGIT_OR_SPECIAL = Pattern.compile("[0-9]|[^A-Za-z0-9\\s]");
    private static final Pattern HAS_WHITESPACE = Pattern.compile("\\s");
    private static final long RESET_COOLDOWN_SECONDS = 900L;
    private static final int MAX_COOLDOWN_ENTRIES = 2_000;

    private final java.util.Map<Long, Instant> resetRequestCooldowns = new java.util.concurrent.ConcurrentHashMap<>();

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final NotificationService notificationService;
    private final AuditLogService auditLogService;
    private final TokenRevocationService tokenRevocationService;
    private final Duration lockoutDuration;
    /** 없는 이메일로 로그인할 때도 비밀번호 비교 시간을 똑같이 쓰기 위한 더미 해시 */
    private final String dummyPasswordHash;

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
        this.dummyPasswordHash = passwordEncoder.encode("timing-equalizer-not-a-real-password");
    }

    /** 실패 횟수·잠금 상태는 예외를 던져도 저장되어야 하므로 ApiException에서 롤백하지 않습니다. */
    @Transactional(noRollbackFor = ApiException.class)
    public LoginResponseDto login(LoginRequestDto request) {
        String email = normalizeEmail(request.email());
        // 동시 로그인 시도로 5회 실패 잠금을 우회하지 못하도록 사용자 행에 비관적 쓰기 락 적용
        User user = userRepository.findForUpdateByEmailIgnoreCase(email).orElse(null);

        if (user == null) {
            safeMatches(request.password(), dummyPasswordHash);
            throw invalidCredentials();
        }
        Instant now = Instant.now();
        if (user.releaseExpiredLock(now)) {
            auditLogService.recordSystem("계정 자동 잠금 해제 (잠금 시간 경과)",
                    user.getName() + " (" + user.getEmail() + ")");
        }
        if (user.getStatus() == UserStatus.LOCKED) {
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

    private static String lockedMessage(User user, Instant now) {
        if (user.getLockedUntil() == null) {
            return "잠긴 계정입니다. 입학홍보처 관리자에게 잠금 해제를 요청해 주세요.";
        }
        long minutes = Math.max(1L, (Duration.between(now, user.getLockedUntil()).getSeconds() + 59) / 60);
        return "5회 실패로 잠긴 계정입니다. 약 " + minutes
                + "분 뒤 다시 시도하거나 입학홍보처 관리자에게 잠금 해제를 요청해 주세요.";
    }

    @Transactional(readOnly = true)
    public UserSummaryResponseDto me(Long userId) {
        return UserSummaryResponseDto.from(loadActiveUser(userId));
    }

    @Transactional
    public void changePassword(Long userId, ChangePasswordRequestDto request) {
        changePassword(userId, request, null);
    }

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
        userRepository.flush();
        // 현재 호출 세션 외 이전에 발급된 모든 타 세션 토큰을 즉시 무효화
        tokenRevocationService.revokeOtherTokensForUser(user.getId(), currentRawToken);
        auditLogService.record(user.getId(), user.getName(), "비밀번호 변경",
                user.getName() + " (" + user.getEmail() + ")");
    }

    /**
     * 비밀번호 초기화 요청: 관리자 알림만 남기고, 계정이 있든 없든 똑같이 성공 응답합니다.
     */
    @Transactional
    public void requestPasswordReset(String rawEmail) {
        String email = normalizeEmail(rawEmail);
        Instant now = Instant.now();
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

    private boolean safeMatches(String rawPassword, String encodedHash) {
        if (rawPassword == null || rawPassword.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_PASSWORD_BYTES) {
            passwordEncoder.matches("bcrypt-length-guard-dummy", dummyPasswordHash);
            return false;
        }
        return passwordEncoder.matches(rawPassword, encodedHash);
    }

    private User loadActiveUser(Long userId) {
        return userRepository.findById(userId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS",
                "교내 이메일 또는 비밀번호가 올바르지 않습니다. (5회 연속 실패 시 보안상 자동 잠금됩니다)");
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}
