package kr.cnsu.shortsapi.admin.dto;

/**
 * S08 관리자 임시 비밀번호 재발급 응답 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 사용자 관리 탭 '임시 비밀번호 발급' 모달 → {@code POST /api/v1/admin/users/{id}/reset-password}</li>
 *   <li>연결 서비스/DB: {@code AdminUserService#resetPassword} → {@code users} 테이블(BCrypt 해시 및 {@code must_change_password = true} 저장)</li>
 *   <li>보안 규칙: 평문 임시 비밀번호는 이 응답에서만 단 1회 노출되며 서버 로그·감사 로그·DB 어디에도 평문으로 남기지 않습니다.</li>
 * </ul>
 *
 * @param tempPassword 새로 발급된 1회용 임시 비밀번호 원문
 * @param name         비밀번호가 초기화된 대상 사용자 이름(관리자 확인용)
 * @param email        비밀번호가 초기화된 대상 사용자 교내 이메일
 */
public record TempPasswordResponseDto(
        String tempPassword,
        String name,
        String email
) {}