package kr.cnsu.shortsapi.admin.dto;

public record AuditLogResponseDto(
        Long id,
        String actor,
        String action,
        String target,
        String createdAt
) {}