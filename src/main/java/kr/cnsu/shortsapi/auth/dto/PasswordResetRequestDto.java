package kr.cnsu.shortsapi.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 비밀번호 초기화 요청 DTO({@code POST /api/v1/auth/password-reset-request}).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>프론트엔드: S01 로그인 화면의 "비밀번호를 잊으셨나요?" 초기화 요청 모달({@code src/lib/api/auth.ts})</li>
 *   <li>백엔드: {@link kr.cnsu.shortsapi.auth.controller.AuthController#requestPasswordReset} → {@link kr.cnsu.shortsapi.auth.service.AuthService#requestPasswordReset}</li>
 * </ul>
 *
 * <p>보안 규칙:
 * <ul>
 *   <li>입력된 이메일이 실제 계정에 존재하지 않거나 비활성 상태여도 API 응답은 동일하게 {@code 204 No Content}를 반환해 계정 열거 공격을 차단합니다.</li>
 * </ul>
 *
 * @param email 관리자에게 임시 비밀번호 발급을 요청할 교내 이메일 (최대 120자)
 */
public record PasswordResetRequestDto(
        @NotBlank @Email @Size(max = 120) String email
) {}