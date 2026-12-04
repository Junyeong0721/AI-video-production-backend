package kr.cnsu.shortsapi.common.dto;

import java.util.Map;

public record ErrorResponseDto(
        String code,
        String message,
        Map<String, String> fieldErrors
) {
    public static ErrorResponseDto of(String code, String message) {
        return new ErrorResponseDto(code, message, null);
    }
}