package kr.cnsu.shortsapi.auth.dto;

public record LoginResponseDto(
        UserSummaryResponseDto user,
        String accessToken
) {}