package kr.cnsu.shortsapi.admin.service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.admin.dto.CreateUserRequestDto;
import kr.cnsu.shortsapi.admin.dto.CreatedUserResponseDto;
import kr.cnsu.shortsapi.admin.dto.TempPasswordResponseDto;
import kr.cnsu.shortsapi.admin.dto.UpdateUserRequestDto;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.auth.dto.UserSummaryResponseDto;
import kr.cnsu.shortsapi.auth.service.TokenRevocationService;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S08 관리자 사용자 계정 라이프사이클 관리 서비스.
 *
 * <ul>
 *   <li>연결 화면/API: {@code AdminUserController} ({@code /api/v1/admin/users})</li>
 *   <li>연결 DB/서비스: {@link UserRepository} ({@code users}), {@link TokenRevocationService} (JWT 즉시 폐기),
 *       {@link AuditLogService} ({@code audit_logs})</li>
 *   <li>핵심 보안 및 운영 불변식:
 *     <ul>
 *       <li>충남도립대학교 교내 이메일({@code @cnsu.ac.kr}) 도메인만 등록 허용</li>
 *       <li>자기 보호 가드: 본인 역할 변경·본인 비활성화·본인 임시 비밀번호 초기화 금지</li>
 *       <li>마지막 활성 관리자 보호: DB 비관적 행 잠금({@code FOR UPDATE ORDER BY id ASC})으로 동시 강등/비활성화 경합과 AB-BA 데드락을 차단해
 *           시스템에 활성 관리자가 항상 1명 이상 남도록 보장</li>
 *       <li>세션 무효화: 역할 변경·비활성화·비밀번호 초기화 시 대상자의 기존 발급 JWT를 전면 폐기</li>
 *       <li>모든 계정 변경 이력은 감사 로그에 남기되, 1회용 임시 비밀번호 원문은 절대 로그에 기록하지 않음</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@Service
public class AdminUserService {

    // ==========================================================================
    // 1. 정책 상수 및 의존성
    // ==========================================================================

    private static final Pattern CNSU_EMAIL = Pattern.compile("^[a-z0-9._%+-]+@cnsu\\.ac\\.kr$");
    /** 혼동하기 쉬운 문자(I, O, l, 0, 1)를 제외해 관리자가 전달할 때 오독을 줄인 임시 비밀번호 문자셋 */
    private static final String TEMP_PASSWORD_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    private static final int TEMP_PASSWORD_RANDOM_LENGTH = 8;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogService auditLogService;
    private final AdminGuard adminGuard;
    private final TokenRevocationService tokenRevocationService;
    /** 암호학적으로 안전한 난수 생성기(1회용 임시 비밀번호 생성 전용) */
    private final SecureRandom random = new SecureRandom();

    public AdminUserService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            AuditLogService auditLogService,
            AdminGuard adminGuard,
            TokenRevocationService tokenRevocationService
    ) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.auditLogService = auditLogService;
        this.adminGuard = adminGuard;
        this.tokenRevocationService = tokenRevocationService;
    }

    // ==========================================================================
    // 2. 사용자 목록 조회 및 신규 계정 생성
    // ==========================================================================

    /** 전체 사용자 계정 목록을 가입 순서(ID 오름차순)로 조회합니다. (관리자 전용) */
    @Transactional(readOnly = true)
    public List<UserSummaryResponseDto> listUsers(Long actorId) {
        adminGuard.requireActiveAdmin(actorId);
        return userRepository.findAllByOrderByIdAsc().stream()
                .map(UserSummaryResponseDto::from)
                .toList();
    }

    /**
     * 신규 교내 사용자를 등록하고 계정별 고유 1회용 임시 비밀번호를 발급합니다.
     *
     * <p><strong>보안 배경:</strong> 모든 신규 계정에 고정 초기 비밀번호를 사용하면 공개 저장소나 추측으로
     * 첫 로그인을 탈취당할 수 있으므로, 계정마다 {@link SecureRandom} 기반 임시 비밀번호를 발급하고
     * {@code mustChangePassword = true}로 첫 로그인 직후 비밀번호 변경을 강제합니다.
     */
    @Transactional
    public CreatedUserResponseDto createUser(Long actorId, CreateUserRequestDto request) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        String email = request.email().trim().toLowerCase(Locale.ROOT);

        if (!CNSU_EMAIL.matcher(email).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_EMAIL_DOMAIN",
                    "충남도립대학교 교내 이메일(@cnsu.ac.kr) 형식만 등록할 수 있습니다.");
        }
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS",
                    "이미 등록된 이메일 주소입니다.");
        }

        String tempPassword = generateTempPassword();
        User user = userRepository.save(User.create(
                request.name().trim(),
                request.dept().trim(),
                email,
                passwordEncoder.encode(tempPassword),
                request.role(),
                UserStatus.ACTIVE,
                true
        ));
        audit(actor, "사용자 추가", user);
        return CreatedUserResponseDto.of(UserSummaryResponseDto.from(user), tempPassword);
    }

    // ==========================================================================
    // 3. 사용자 정보·역할 수정 및 계정 활성 상태 전환 (동시성 잠금 + 자기 보호)
    // ==========================================================================

    /**
     * 사용자의 이름·소속 부서·역할을 수정합니다.
     *
     * <p><strong>동시성 및 보안 처리 흐름:</strong>
     * <ol>
     *   <li>역할이 {@code ADMIN} 외로 변경될 가능성이 있으면 먼저 실질 활성 관리자 행을 {@code id ASC} 순서로 선잠금해
     *       동시 강등 경합(관리자 0명 발생)과 트랜잭션 간 AB-BA 데드락을 방지합니다.</li>
     *   <li>본인 역할 변경 및 마지막 활성 관리자 강등을 차단합니다.</li>
     *   <li>역할이 실제로 바뀌면 DB에 즉시 flush한 뒤 기존 발급 JWT를 전면 폐기해 이전 권한 토큰 잔존을 차단합니다.</li>
     * </ol>
     */
    @Transactional
    public UserSummaryResponseDto updateUser(Long actorId, Long userId, UpdateUserRequestDto request) {
        // 마지막 활성 관리자 강등 경합 및 AB-BA 데드락 방지를 위해 실질 활성 관리자(잠금 만료 포함) 행을 id 오름차순으로 선잠금 (v2.24)
        List<User> lockedAdmins = request.role() != UserRole.ADMIN
                ? userRepository.findEffectivelyActiveForUpdateByRoleOrderByIdAsc(UserRole.ADMIN, Instant.now())
                : List.of();
        User actor = adminGuard.requireActiveAdmin(actorId);
        User target = loadUserForUpdate(userId);
        UserRole prevRole = target.getRole();
        boolean roleChanged = prevRole != request.role();

        // 자기 보호 가드: 관리자가 실수로 자기 역할을 강등해 관리 권한을 잃는 사고를 차단합니다.
        if (roleChanged && target.getId().equals(actor.getId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CANNOT_CHANGE_OWN_ROLE",
                    "본인 계정의 역할은 변경할 수 없습니다.");
        }
        if (roleChanged && isLastActiveAdmin(target, lockedAdmins)) {
            throw lastAdminError();
        }

        target.updateProfile(request.name().trim(), request.dept().trim(), request.role());
        if (roleChanged) {
            // 역할 변경을 DB에 선반영한 뒤 토큰 폐기 시각을 기록해 경계 시점의 구 권한 토큰 사용을 막습니다.
            userRepository.flush();
            tokenRevocationService.revokeAllForUser(target.getId());
            auditLogService.record(actor.getId(), actor.getName(), "사용자 역할 변경",
                    target.getName() + " (" + target.getEmail() + ", " + prevRole + " → " + request.role() + ")");
        } else {
            audit(actor, "사용자 정보 수정", target);
        }
        return UserSummaryResponseDto.from(target);
    }

    /**
     * 사용자 계정의 활성 상태를 {@code ACTIVE ↔ INACTIVE}로 전환합니다.
     *
     * <p>로그인 실패로 잠긴({@code LOCKED}) 계정은 이 API로 바로 활성화하지 않고 전용 잠금 해제({@link #unlock})
     * 절차를 거치게 해 의도적인 잠금 해제를 감사 로그에 명확히 구분합니다.
     */
    @Transactional
    public UserSummaryResponseDto changeStatus(Long actorId, Long userId, UserStatus newStatus) {
        if (newStatus == UserStatus.LOCKED) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS",
                    "계정 상태는 ACTIVE 또는 INACTIVE로만 바꿀 수 있습니다.");
        }
        // 비활성화 시에도 updateUser와 동일한 id ASC 순서 선잠금으로 마지막 활성 관리자 보호 및 데드락 방지
        List<User> lockedAdmins = newStatus == UserStatus.INACTIVE
                ? userRepository.findEffectivelyActiveForUpdateByRoleOrderByIdAsc(UserRole.ADMIN, Instant.now())
                : List.of();
        User actor = adminGuard.requireActiveAdmin(actorId);
        User target = loadUserForUpdate(userId);

        if (newStatus == UserStatus.INACTIVE) {
            if (target.getId().equals(actor.getId())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "CANNOT_DEACTIVATE_SELF",
                        "본인 계정은 비활성화할 수 없습니다.");
            }
            if (isLastActiveAdmin(target, lockedAdmins)) {
                throw lastAdminError();
            }
        } else if (newStatus == UserStatus.ACTIVE && target.getStatus() == UserStatus.LOCKED && !target.isActive()) {
            throw new ApiException(HttpStatus.CONFLICT, "USER_LOCKED",
                    "잠긴 계정은 잠금 해제 메뉴를 이용해 해제해 주세요.");
        }

        target.changeStatus(newStatus);
        userRepository.flush();
        if (newStatus == UserStatus.INACTIVE) {
            // 비활성화 시 기존 발급 JWT 폐기 (추후 재활성화 시 구 토큰 부활 차단)
            tokenRevocationService.revokeAllForUser(target.getId());
        }
        audit(actor, newStatus == UserStatus.INACTIVE ? "계정 비활성화" : "계정 활성화", target);
        return UserSummaryResponseDto.from(target);
    }

    // ==========================================================================
    // 4. 잠금 해제 및 임시 비밀번호 재발급
    // ==========================================================================

    /**
     * 로그인 연속 실패로 잠긴({@code LOCKED}) 계정의 잠금을 풀고 실패 카운터를 초기화합니다.
     */
    @Transactional
    public UserSummaryResponseDto unlock(Long actorId, Long userId) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        User target = loadUserForUpdate(userId);
        if (target.getStatus() != UserStatus.LOCKED) {
            throw new ApiException(HttpStatus.CONFLICT, "USER_NOT_LOCKED",
                    "잠금 상태인 계정만 잠금을 해제할 수 있습니다.");
        }

        target.unlock();
        audit(actor, "계정 잠금 해제", target);
        return UserSummaryResponseDto.from(target);
    }

    /**
     * 타 사용자 계정에 새 1회용 임시 비밀번호를 발급하고 기존 세션을 전면 무효화합니다.
     *
     * <p><strong>보안 원칙:</strong> 임시 비밀번호 원문은 이 반환값으로 단 한 번만 전달하며,
     * 서버 DB에는 BCrypt 해시만 저장하고 감사 로그에도 평문을 남기지 않습니다.
     */
    @Transactional
    public TempPasswordResponseDto resetPassword(Long actorId, Long userId) {
        User actor = adminGuard.requireActiveAdmin(actorId);
        User target = loadUserForUpdate(userId);
        if (target.getId().equals(actor.getId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CANNOT_RESET_OWN_PASSWORD",
                    "본인 계정은 상단 '비밀번호 변경' 메뉴를 이용해 주세요.");
        }
        if (target.getStatus() == UserStatus.INACTIVE) {
            throw new ApiException(HttpStatus.CONFLICT, "ACCOUNT_INACTIVE",
                    "비활성화된 계정은 먼저 활성화한 뒤 임시 비밀번호를 발급해 주세요.");
        }

        String tempPassword = generateTempPassword();
        target.resetPassword(passwordEncoder.encode(tempPassword));
        userRepository.flush();
        // 초기화 이전에 발급된 기존 세션 JWT 전면 무효화 (탈취 토큰 재활성화 차단)
        tokenRevocationService.revokeAllForUser(target.getId());
        audit(actor, "임시 비밀번호 발급", target);
        return new TempPasswordResponseDto(tempPassword, target.getName(), target.getEmail());
    }

    // ==========================================================================
    // 5. 내부 헬퍼 — 행 잠금 조회 · 마지막 관리자 판정 · 임시 비밀번호 생성
    // ==========================================================================

    /** 수정 대상 사용자 행에 {@code FOR UPDATE} 비관적 잠금을 걸어 조회합니다. */
    private User loadUserForUpdate(Long userId) {
        return userRepository.findForUpdateById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND",
                        "사용자를 찾을 수 없습니다."));
    }

    /**
     * 대상자가 현재 활성 관리자인 동시에 선잠금된 실질 활성 관리자 수가 1명 이하인지 확인합니다.
     */
    private boolean isLastActiveAdmin(User target, List<User> lockedAdmins) {
        return target.getRole() == UserRole.ADMIN
                && target.isActive()
                && lockedAdmins.size() <= 1;
    }

    /** 마지막 활성 관리자 보호 위반 시 반환할 {@code 409 CONFLICT} 예외를 생성합니다. */
    private static ApiException lastAdminError() {
        return new ApiException(HttpStatus.CONFLICT, "LAST_ACTIVE_ADMIN",
                "최소 1명의 활성 관리자가 필요합니다.");
    }

    /** 사용자 관리 작업 내역을 {@code 이름 (이메일)} 형식으로 감사 로그에 기록합니다. */
    private void audit(User actor, String action, User target) {
        auditLogService.record(actor.getId(), actor.getName(), action,
                target.getName() + " (" + target.getEmail() + ")");
    }

    /**
     * {@code "Cnsu!"} 접두사와 8자리 난수를 결합해 1회용 임시 비밀번호를 생성합니다.
     *
     * <p>예: {@code Cnsu!k7Rm2xQp} — 대문자·소문자·특수문자·숫자 조합을 보장해 비밀번호 정책을 항상 충족합니다.
     */
    private String generateTempPassword() {
        StringBuilder sb = new StringBuilder("Cnsu!");
        for (int i = 0; i < TEMP_PASSWORD_RANDOM_LENGTH; i++) {
            sb.append(TEMP_PASSWORD_CHARS.charAt(random.nextInt(TEMP_PASSWORD_CHARS.length())));
        }
        return sb.toString();
    }
}
