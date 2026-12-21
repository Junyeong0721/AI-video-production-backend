package kr.cnsu.shortsapi.admin.dto;

/**
 * S08 관리자 감사 로그 목록 조회 응답 DTO.
 *
 * <ul>
 *   <li>연결 화면/API: S08 감사 로그 탭({@code listAuditLogsApi}) → {@code GET /api/v1/admin/audit-logs}</li>
 *   <li>연결 서비스/DB: {@code AuditLogService} → {@code audit_logs} 테이블</li>
 *   <li>보안 규칙: 임시 비밀번호 원문·API 키 등 민감 시크릿은 {@code target} 문자열에 절대 기록하지 않습니다.</li>
 * </ul>
 *
 * @param id        감사 로그 PK
 * @param actor     작업을 수행한 사용자 표시명(당시 이름 스냅샷)
 * @param action    수행된 운영 액션 요약 (예: "사용자 추가", "운영 정책 · 권한 저장")
 * @param target    영향 대상 설명 (예: 대상 사용자 이름·이메일, 정책 요약)
 * @param createdAt 작업 기록 시각(KST 포맷 문자열)
 */
public record AuditLogResponseDto(
        Long id,
        String actor,
        String action,
        String target,
        String createdAt
) {}