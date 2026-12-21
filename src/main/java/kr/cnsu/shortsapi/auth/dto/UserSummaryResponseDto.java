package kr.cnsu.shortsapi.auth.dto;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;

/**
 * 프론트엔드에 노출하는 사용자 요약 응답 DTO({@code UserSummary} 타입과 1:1 대응).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>사용 API: 로그인({@code /api/v1/auth/login}), 내 정보({@code /api/v1/auth/me}), 관리자 사용자 목록·상세 API</li>
 *   <li>엔티티: {@link User} ({@code users} 테이블) — {@code passwordHash} 등 민감 정보는 절대 포함하지 않습니다.</li>
 * </ul>
 *
 * <p>표시 규칙:
 * <ul>
 *   <li>{@code lastLoginAt}은 한국 표준시(KST) {@code "yyyy-MM-dd HH:mm"} 문자열이며, 로그인 이력이 없으면 {@code "-"}입니다.</li>
 *   <li>로그인 실패로 자동 잠긴 계정의 잠금 해제 시각({@code lockedUntil})이 이미 지났다면, DB 쓰기 전이라도
 *       화면에는 즉시 {@link UserStatus#ACTIVE}와 실패 횟수 {@code 0}으로 표시합니다.</li>
 * </ul>
 *
 * @param id                 사용자 고유 ID
 * @param name               사용자 이름
 * @param dept               소속 부서 또는 학과
 * @param email              교내 포털 이메일
 * @param role               포털 권한 역할 ({@code REQUESTER} / {@code REVIEWER} / {@code ADMIN})
 * @param status             계정 상태 (만료된 자동 잠금은 조회 시 {@code ACTIVE}로 보정)
 * @param failedLoginCount   연속 로그인 실패 횟수 (0~5)
 * @param lastLoginAt        마지막 로그인 시각 (KST {@code yyyy-MM-dd HH:mm}, 미로그인 시 {@code "-"})
 * @param mustChangePassword 다음 화면 진입 시 비밀번호 강제 변경 필요 여부 (임시 비밀번호 발급 시 {@code true})
 */
public record UserSummaryResponseDto(
        Long id,
        String name,
        String dept,
        String email,
        UserRole role,
        UserStatus status,
        int failedLoginCount,
        String lastLoginAt,
        boolean mustChangePassword
) {

    /** 마지막 로그인 시각을 한국 표준시(KST) 분 단위로 포맷하기 위한 포맷터 */
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    /**
     * {@link User} 엔티티를 프론트엔드 {@code UserSummary} 응답 DTO로 변환합니다.
     *
     * @param user 변환 대상 사용자 엔티티
     * @return 민감 정보가 제외되고 자동 잠금 만료가 반영된 사용자 요약 DTO
     */
    public static UserSummaryResponseDto from(User user) {
        // 읽기 전용 조회(예: 관리자 사용자 목록, /me)에서는 DB를 갱신하지 않더라도,
        // 자동 잠금 해제 시각이 이미 경과한 계정을 실제 로그인 가능 상태(ACTIVE, 실패 0회)와 일치시켜 보여줌
        boolean expiredAutoLock = user.getStatus() == UserStatus.LOCKED
                && user.getLockedUntil() != null
                && !java.time.Instant.now().isBefore(user.getLockedUntil());
        return new UserSummaryResponseDto(
                user.getId(),
                user.getName(),
                user.getDept(),
                user.getEmail(),
                user.getRole(),
                expiredAutoLock ? UserStatus.ACTIVE : user.getStatus(),
                expiredAutoLock ? 0 : user.getFailedLoginCount(),
                user.getLastLoginAt() == null ? "-" : KST_MINUTE.format(user.getLastLoginAt()),
                user.isMustChangePassword()
        );
    }
}
