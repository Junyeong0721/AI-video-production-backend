package kr.cnsu.shortsapi.admin.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.UserRole;

/**
 * S08 관리자 신규 사용자 등록 요청 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 사용자 추가 폼 → {@code POST /api/v1/admin/users}</li>
 *   <li>연결 서비스/DB: {@code AdminUserService#createUser} → {@code users} 테이블</li>
 *   <li>유효성 규칙:
 *     <ul>
 *       <li>{@code @Email} 형식 검증 외에도 서비스 계층에서 충남도립대학교 교내 도메인({@code @cnsu.ac.kr})과 중복 여부를 검증합니다.</li>
 *       <li>비밀번호는 요청으로 받지 않고 서버가 계정마다 고유한 1회용 임시 비밀번호를 생성합니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * @param name  사용자 실명 (최대 60자)
 * @param dept  소속 학과 또는 행정 부서명 (최대 80자)
 * @param email 교내 이메일 주소 (소문자 정규화 후 중복 검사, 최대 120자)
 * @param role  초기 부여 역할 (REQUESTER / REVIEWER / ADMIN)
 */
public record CreateUserRequestDto(
        @NotBlank @Size(max = 60) String name,
        @NotBlank @Size(max = 80) String dept,
        @NotBlank @Email @Size(max = 120) String email,
        @NotNull UserRole role
) {}