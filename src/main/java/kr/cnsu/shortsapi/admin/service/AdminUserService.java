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
 * S08 사용자 관리. 프론트 목업(mock-store)과 같은 규칙을 서버에서 한 번 더 지킵니다.
 * - 교내 이메일(@cnsu.ac.kr)만 등록
 * - 본인 역할 변경·본인 비활성화 금지
 * - 활성 관리자는 항상 1명 이상
 * - 모든 변경은 감사 로그에 기록
 */
@Service
public class AdminUserService {

    private static final Pattern CNSU_EMAIL = Pattern.compile("^[a-z0-9._%+-]+@cnsu\\.ac\\.kr$");
    private static final String TEMP_PASSWORD_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    private static final int TEMP_PASSWORD_RANDOM_LENGTH = 8;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogService auditLogService;
    private final AdminGuard adminGuard;
    private final TokenRevocationService tokenRevocationService;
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

    @Transactional(readOnly = true)
    public List<UserSummaryResponseDto> listUsers(Long actorId) {
        adminGuard.requireActiveAdmin(actorId);
        return userRepository.findAllByOrderByIdAsc().stream()
                .map(UserSummaryResponseDto::from)
                .toList();
    }

    /**
     * 새 사용자는 계정마다 다른 1회용 임시 비밀번호로 만들고, 첫 로그인 때 변경을 강제합니다.
     * (예전에는 모든 계정이 같은 초기 비밀번호를 써서, 공개 저장소에 적힌 값으로 첫 로그인을 가로챌 수 있었습니다.)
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

        if (roleChanged && target.getId().equals(actor.getId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CANNOT_CHANGE_OWN_ROLE",
                    "본인 계정의 역할은 변경할 수 없습니다.");
        }
        if (roleChanged && isLastActiveAdmin(target, lockedAdmins)) {
            throw lastAdminError();
        }

        target.updateProfile(request.name().trim(), request.dept().trim(), request.role());
        if (roleChanged) {
            userRepository.flush();
            tokenRevocationService.revokeAllForUser(target.getId());
            auditLogService.record(actor.getId(), actor.getName(), "사용자 역할 변경",
                    target.getName() + " (" + target.getEmail() + ", " + prevRole + " → " + request.role() + ")");
        } else {
            audit(actor, "사용자 정보 수정", target);
        }
        return UserSummaryResponseDto.from(target);
    }

    /** 프론트 토글 버튼: ACTIVE ↔ INACTIVE. 잠금(LOCKED)은 잠금 해제 API로만 풉니다. */
    @Transactional
    public UserSummaryResponseDto changeStatus(Long actorId, Long userId, UserStatus newStatus) {
        if (newStatus == UserStatus.LOCKED) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS",
                    "계정 상태는 ACTIVE 또는 INACTIVE로만 바꿀 수 있습니다.");
        }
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

    /** 임시 비밀번호는 응답으로 딱 한 번만 돌려주고, 서버에는 해시만 남깁니다. 감사 로그에도 남기지 않습니다. */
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

    private User loadUserForUpdate(Long userId) {
        return userRepository.findForUpdateById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND",
                        "사용자를 찾을 수 없습니다."));
    }

    private boolean isLastActiveAdmin(User target, List<User> lockedAdmins) {
        return target.getRole() == UserRole.ADMIN
                && target.isActive()
                && lockedAdmins.size() <= 1;
    }

    private static ApiException lastAdminError() {
        return new ApiException(HttpStatus.CONFLICT, "LAST_ACTIVE_ADMIN",
                "최소 1명의 활성 관리자가 필요합니다.");
    }

    private void audit(User actor, String action, User target) {
        auditLogService.record(actor.getId(), actor.getName(), action,
                target.getName() + " (" + target.getEmail() + ")");
    }

    /** 예: Cnsu!k7Rm2xQp — 영문 + 특수문자 + 숫자가 섞여 비밀번호 규칙을 항상 통과합니다. */
    private String generateTempPassword() {
        StringBuilder sb = new StringBuilder("Cnsu!");
        for (int i = 0; i < TEMP_PASSWORD_RANDOM_LENGTH; i++) {
            sb.append(TEMP_PASSWORD_CHARS.charAt(random.nextInt(TEMP_PASSWORD_CHARS.length())));
        }
        return sb.toString();
    }
}
