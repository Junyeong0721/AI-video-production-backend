package kr.cnsu.shortsapi.admin.dto;

import kr.cnsu.shortsapi.auth.dto.UserSummaryResponseDto;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;

/**
 * S08 관리자 신규 사용자 생성 응답 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 사용자 관리 탭 신규 계정 발급 모달 → {@code POST /api/v1/admin/users}</li>
 *   <li>연결 서비스/DB: {@code AdminUserService#createUser} → {@code users} 테이블</li>
 *   <li>보안 규칙:
 *     <ul>
 *       <li>1회용 임시 비밀번호({@code tempPassword})는 계정 생성 직후 이 응답에서만 단 한 번 평문으로 노출되며,
 *           DB에는 BCrypt 해시만 저장하고 감사 로그에도 남기지 않습니다.</li>
 *       <li>신규 사용자는 {@code mustChangePassword = true}로 생성되어 첫 로그인 직후 비밀번호 변경이 강제됩니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * @param id                 생성된 사용자 PK
 * @param name               사용자 이름
 * @param dept               소속 학과·부서명
 * @param email              교내 이메일 주소(@cnsu.ac.kr)
 * @param role               부여된 역할(REQUESTER / REVIEWER / ADMIN)
 * @param status             계정 상태(생성 시 ACTIVE)
 * @param failedLoginCount   연속 로그인 실패 횟수(초기값 0)
 * @param lastLoginAt        최근 로그인 시각 문자열(신규 생성 시 빈 문자열/null)
 * @param mustChangePassword 첫 로그인 시 비밀번호 변경 강제 여부(항상 true)
 * @param tempPassword       관리자가 사용자에게 전달할 1회용 임시 비밀번호 원문
 */
public record CreatedUserResponseDto(
        Long id,
        String name,
        String dept,
        String email,
        UserRole role,
        UserStatus status,
        int failedLoginCount,
        String lastLoginAt,
        boolean mustChangePassword,
        String tempPassword
) {

    /**
     * 기본 사용자 요약 DTO({@link UserSummaryResponseDto})에 방금 생성한 1회용 임시 비밀번호를 합쳐 응답 DTO를 만듭니다.
     */
    public static CreatedUserResponseDto of(UserSummaryResponseDto user, String tempPassword) {
        return new CreatedUserResponseDto(
                user.id(),
                user.name(),
                user.dept(),
                user.email(),
                user.role(),
                user.status(),
                user.failedLoginCount(),
                user.lastLoginAt(),
                user.mustChangePassword(),
                tempPassword
        );
    }
}
