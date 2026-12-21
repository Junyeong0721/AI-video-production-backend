package kr.cnsu.shortsapi.common.dto;

import java.util.Map;

/**
 * 모든 REST API 오류 응답의 공통 JSON 스키마 DTO.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>{@link kr.cnsu.shortsapi.common.exception.GlobalExceptionHandler}와
 *       보안 필터({@link kr.cnsu.shortsapi.common.config.SecurityConfig},
 *       {@link kr.cnsu.shortsapi.common.config.AccountEnforcementFilter},
 *       {@link kr.cnsu.shortsapi.common.config.ApiRateLimitFilter})가 공통으로 반환하는 에러 포맷입니다.</li>
 *   <li>프론트엔드({@code apiFetch})는 {@code code}로 분기(예: {@code UNAUTHORIZED}, {@code PASSWORD_CHANGE_REQUIRED})하고
 *       {@code message} 및 {@code fieldErrors}를 사용자 토스트·폼 에러 메시지로 표시합니다.</li>
 * </ul>
 *
 * @param code        기계 판독용 에러 코드 (예: {@code VALIDATION_ERROR}, {@code NOT_FOUND}, {@code TOO_MANY_REQUESTS})
 * @param message     사용자에게 그대로 노출 가능한 한국어 안내 메시지
 * @param fieldErrors {@code @Valid} 입력값 검증 실패 시 {@code 필드명 → 오류 사유} 맵 (단순 오류에서는 {@code null})
 */
public record ErrorResponseDto(
        String code,
        String message,
        Map<String, String> fieldErrors
) {
    /** 필드 단위 검증 오류가 없는 일반 비즈니스/보안 오류 응답을 생성합니다. */
    public static ErrorResponseDto of(String code, String message) {
        return new ErrorResponseDto(code, message, null);
    }
}