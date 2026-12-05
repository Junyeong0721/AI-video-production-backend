package kr.cnsu.shortsapi.admin.controller;

import java.util.List;
import kr.cnsu.shortsapi.admin.dto.AuditLogResponseDto;
import kr.cnsu.shortsapi.admin.service.AdminGuard;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * S08 감사 로그 조회 — 프론트엔드 admin.ts (listAuditLogsApi). 관리자 전용.
 * 쿼리: q(검색어), page(0부터), size(기본 100, 최대 500)
 */
@RestController
@RequestMapping("/api/v1/admin/audit-logs")
@RequiredArgsConstructor
public class AdminAuditLogController {

    private final AuditLogService auditLogService;
    private final AdminGuard adminGuard;

    @GetMapping
    public List<AuditLogResponseDto> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        adminGuard.requireActiveAdmin(Long.valueOf(jwt.getSubject()));
        return auditLogService.search(q, page, size);
    }
}
