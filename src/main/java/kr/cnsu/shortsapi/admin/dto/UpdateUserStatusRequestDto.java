package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.NotNull;
import kr.cnsu.shortsapi.common.enums.UserStatus;

/**
 * S08 관리자 사용자 계정 활성/비활성 전환 요청 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 사용자 목록 활성 토글 스위치 → {@code PATCH /api/v1/admin/users/{id}/status}</li>
 *   <li>연결 서비스/DB: {@code AdminUserService#changeStatus} → {@code users} 테이블</li>
 *   <li>허용 값 규칙: {@link UserStatus#ACTIVE} 또는 {@link UserStatus#INACTIVE}만 허용됩니다.
 *       {@link UserStatus#LOCKED} 지정은 거부되며, 잠긴 계정의 해제는 전용 {@code POST /unlock} API를 사용해야 합니다.</li>
 * </ul>
 *
 * @param status 전환할 대상 계정 상태 ({@code ACTIVE} 또는 {@code INACTIVE})
 */
public record UpdateUserStatusRequestDto(
        @NotNull UserStatus status
) {}