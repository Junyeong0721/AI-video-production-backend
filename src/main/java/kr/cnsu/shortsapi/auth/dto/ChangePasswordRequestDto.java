package kr.cnsu.shortsapi.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 비밀번호 변경 요청 DTO({@code POST /api/v1/auth/change-password}).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>프론트엔드: 초기 임시 비밀번호 강제 변경 모달 및 내 계정 비밀번호 변경 폼({@code src/lib/api/auth.ts})</li>
 *   <li>백엔드: {@link kr.cnsu.shortsapi.auth.controller.AuthController#changePassword} → {@link kr.cnsu.shortsapi.auth.service.AuthService#changePassword}</li>
 * </ul>
 *
 * <p>검증 규칙:
 * <ul>
 *   <li>1차 Bean Validation으로 필수값·길이 범위를 검사하며, 새 비밀번호 상한(72자)은 BCrypt 72바이트 제한을 고려한 값입니다.</li>
 *   <li>UTF-8 72바이트 초과, 공백 포함, 영문+숫자/특수문자 조합, 기존 비밀번호 동일 여부 등 상세 정책은 {@code AuthService}에서 추가 검증합니다.</li>
 * </ul>
 *
 * @param currentPassword 현재 사용 중인 비밀번호 (본인 확인용, 최대 128자)
 * @param newPassword     새로 설정할 비밀번호 (8~72자, UTF-8 기준 72바이트 이하)
 */
public record ChangePasswordRequestDto(
        @NotBlank @Size(max = 128) String currentPassword,
        @NotBlank @Size(min = 8, max = 72) String newPassword
) {}