package kr.cnsu.shortsapi.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * S01 로그인 요청 DTO({@code POST /api/v1/auth/login}).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>프론트엔드: S01 로그인 화면({@code /login}, {@code src/lib/api/auth.ts})</li>
 *   <li>백엔드: {@link kr.cnsu.shortsapi.auth.controller.AuthController#login} → {@link kr.cnsu.shortsapi.auth.service.AuthService#login}</li>
 * </ul>
 *
 * <p>핵심 규칙:
 * <ul>
 *   <li>이메일은 서비스 계층에서 앞뒤 공백 제거 및 소문자 정규화 후 대소문자 무시로 조회합니다.</li>
 *   <li>{@code remember}가 {@code null}이면 보안상 짧은 기본 세션 TTL(12시간)이 적용됩니다.</li>
 * </ul>
 *
 * @param email    교내 포털 계정 이메일 (최대 120자)
 * @param password 평문 비밀번호 (최대 128자; BCrypt 72바이트 초과는 서비스 계층에서 안전 실패 처리)
 * @param remember '로그인 유지' 체크 여부 ({@code true}면 7일 TTL, {@code false}/{@code null}이면 12시간 TTL)
 */
public record LoginRequestDto(
        @NotBlank @Email @Size(max = 120) String email,
        @NotBlank @Size(max = 128) String password,
        Boolean remember
) {}