package kr.cnsu.shortsapi.admin.dto;

public record TempPasswordResponse(
        String tempPassword,
        String name,
        String email
) {}