package kr.cnsu.shortsapi.admin.dto;

public record TempPasswordResponseDto(
        String tempPassword,
        String name,
        String email
) {}