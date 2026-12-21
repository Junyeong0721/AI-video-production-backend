package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.UserRole;

/**
 * S08 관리자 사용자 기본 정보 및 역할 수정 요청 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 사용자 수정 모달 → {@code PATCH /api/v1/admin/users/{id}}</li>
 *   <li>연결 서비스/DB: {@code AdminUserService#updateUser} → {@code users} 테이블</li>
 *   <li>주의사항:
 *     <ul>
 *       <li>로그인 식별자인 이메일은 수정 대상에서 제외됩니다.</li>
 *       <li>역할 변경 시 본인 강등 및 마지막 활성 관리자 강등이 차단되며, 변경 성공 시 대상자의 기존 JWT는 모두 폐기됩니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * @param name 변경할 사용자 이름 (최대 60자)
 * @param dept 변경할 소속 학과·부서명 (최대 80자)
 * @param role 변경할 시스템 역할 (REQUESTER / REVIEWER / ADMIN)
 */
public record UpdateUserRequestDto(
        @NotBlank @Size(max = 60) String name,
        @NotBlank @Size(max = 80) String dept,
        @NotNull UserRole role
) {}