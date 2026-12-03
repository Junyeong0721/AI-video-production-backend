package kr.cnsu.shortsapi.admin.dto;

public record AuditLogResponse(
        Long id,
        String actor,
        String action,
        String target,
        String createdAt
) {}