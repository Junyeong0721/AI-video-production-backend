package kr.cnsu.shortsapi.auth.dto;

public record LoginResponse(
        UserSummaryResponse user,
        String accessToken
) {}