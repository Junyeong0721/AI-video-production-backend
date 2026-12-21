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
 * S08 관리자 화면의 감사 로그 조회 API 컨트롤러.
 *
 * <ul>
 *   <li>연결 화면/API: 프론트엔드 S08 감사 로그 탭({@code src/lib/api/admin.ts#listAuditLogsApi}) → {@code GET /api/v1/admin/audit-logs}</li>
 *   <li>연결 서비스/DB: {@link AuditLogService}를 통해 {@code audit_logs} 테이블의 운영 변경 이력을 최신순으로 조회합니다.</li>
 *   <li>보안 규칙: {@code SecurityConfig}의 {@code /api/v1/admin/**} ADMIN 역할 검사에 더해,
 *       {@link AdminGuard#requireActiveAdmin(Long)}로 토큰 발급 이후 비활성화·강등된 관리자를 한 번 더 차단합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/audit-logs")
@RequiredArgsConstructor
public class AdminAuditLogController {

    private final AuditLogService auditLogService;
    private final AdminGuard adminGuard;

    /**
     * 감사 로그 목록을 검색어와 페이지 조건으로 조회합니다. (관리자 전용)
     *
     * @param jwt  현재 로그인한 관리자의 JWT(subject = 사용자 ID)
     * @param q    선택 검색어(작업자 이름·액션·대상 문자열 부분 일치)
     * @param page 0부터 시작하는 페이지 번호(미지정 시 서비스 기본값 적용)
     * @param size 페이지당 조회 건수(기본 100, 최대 500 제한)
     * @return 조건에 맞는 감사 로그 목록
     */
    @GetMapping
    public List<AuditLogResponseDto> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        // SecurityConfig 필터 외에 DB 기준 실시간 활성 관리자 여부를 재검증합니다.
        adminGuard.requireActiveAdmin(Long.valueOf(jwt.getSubject()));
        return auditLogService.search(q, page, size);
    }
}
