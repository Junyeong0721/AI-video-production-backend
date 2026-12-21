package kr.cnsu.shortsapi.audit.service;

import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.AuditLogResponseDto;
import kr.cnsu.shortsapi.common.exception.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 포털 내 주요 행위를 감사 로그({@code audit_logs})에 기록하고 검색하는 서비스입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>호출 측: {@code AuthService}, {@code AutoTriggerService}, {@code AutoTriggerScheduler}, 관리자 기능 등 주요 변경/보안 이벤트를 발생시키는 모든 서비스</li>
 *   <li>조회 측: S08 관리자 감사 로그 화면({@code /admin/audit-logs}) 및 관리자 컨트롤러</li>
 *   <li>DB 테이블: PostgreSQL {@code audit_logs} (JPA 엔티티 없이 {@link JdbcTemplate}으로 경량 조회·삽입)</li>
 * </ul>
 *
 * <p>핵심 규칙 및 보안 사항:
 * <ul>
 *   <li>트랜잭션 참여: 별도 {@code @Transactional(REQUIRES_NEW)}를 두지 않아 호출한 업무 트랜잭션과 함께 커밋·롤백됩니다.
 *       (예: 비밀번호 변경이 롤백되면 감사 로그도 함께 롤백되어 실제 상태와 이력이 어긋나지 않습니다.)</li>
 *   <li>입력 안전성: 문자열 길이를 DB 컬럼 상한에 맞게 잘라 저장하며, 검색어에서는 PostgreSQL {@code NUL} 바이트 거부 및 {@code LIKE} 와일드카드({@code %, _, \}) 이스케이프를 적용합니다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AuditLogService {

    /** 스케줄러·자동 잠금 등 사용자가 아닌 시스템이 수행한 작업에 기록하는 작업자명 */
    public static final String SYSTEM_ACTOR = "시스템";
    /** 대량 조회로 인한 메모리/DB 부하를 막기 위한 1회 조회 최대 건수 */
    private static final int MAX_PAGE_SIZE = 500;
    /** 감사 로그 화면 표시용 한국 표준시(KST) 분 단위 포맷터 */
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate jdbcTemplate;

    /**
     * 감사 로그 1건을 {@code audit_logs} 테이블에 기록합니다.
     * 호출자의 기존 트랜잭션에 참여하여 업무 변경과 원자적으로 저장됩니다.
     *
     * @param actorId 작업한 사용자 id (시스템 자동 작업이면 {@code null})
     * @param actor   화면에 보일 작업자 이름 (최대 60자)
     * @param action  수행한 행위 설명 (예: "계정 잠금 해제", 최대 100자)
     * @param target  행위 대상 설명 (예: "박서윤 (requester@cnsu.ac.kr)", 최대 200자)
     */
    public void record(Long actorId, String actor, String action, String target) {
        // DB VARCHAR 길이 초과로 인한 업무 트랜잭션 실패를 막기 위해 저장 직전 안전하게 절단
        jdbcTemplate.update(
                "INSERT INTO audit_logs (actor_id, actor, action, target) VALUES (?, ?, ?, ?)",
                actorId,
                truncate(actor, 60),
                truncate(action, 100),
                truncate(target, 200)
        );
    }

    /** null을 빈 문자열로 정규화하고 컬럼 최대 길이를 넘지 않도록 자릅니다. */
    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * 로그인 실패 자동 잠금·자동 잠금 해제 등 시스템 주체 이벤트를 기록하는 편의 메서드입니다.
     *
     * @param action 수행한 시스템 행위
     * @param target 행위 대상 설명
     */
    public void recordSystem(String action, String target) {
        record(null, SYSTEM_ACTOR, action, target);
    }

    /**
     * 감사 로그를 최신순({@code created_at DESC, id DESC})으로 페이징 조회합니다.
     * 검색어({@code q})가 주어지면 작업자·행위·대상 3개 컬럼을 대소문자 무시 부분 일치({@code ILIKE})로 찾습니다.
     *
     * @param q    선택적 검색어 (최대 100자, NUL 문자 금지)
     * @param page 0부터 시작하는 페이지 번호 (비정상이면 0, 최대 500으로 제한)
     * @param size 페이지당 건수 (비정상이면 100, 최대 {@value #MAX_PAGE_SIZE})
     * @return KST 시각 문자열로 변환된 감사 로그 DTO 목록
     */
    public List<AuditLogResponseDto> search(String q, Integer page, Integer size) {
        // 비정상적으로 큰 OFFSET/LIMIT 요청으로 DB 풀스캔이 발생하는 것을 방지
        int pageSize = size == null || size < 1 ? 100 : Math.min(size, MAX_PAGE_SIZE);
        int pageNo = page == null || page < 0 ? 0 : Math.min(page, 500);

        StringBuilder sql = new StringBuilder("SELECT id, actor, action, target, created_at FROM audit_logs");
        List<Object> args = new ArrayList<>();
        if (q != null && !q.isBlank()) {
            // PostgreSQL 텍스트 파라미터에 NUL(\u0000)이 들어가면 500 드라이버 오류가 발생하므로 400으로 선제 차단
            if (q.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                        "검색어에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.");
            }
            String trimmedQ = q.trim();
            if (trimmedQ.length() > 100) {
                trimmedQ = trimmedQ.substring(0, 100);
            }
            sql.append(" WHERE actor ILIKE ? ESCAPE '\\' OR action ILIKE ? ESCAPE '\\' OR target ILIKE ? ESCAPE '\\'");
            // 사용자가 입력한 %, _, \ 가 LIKE 와일드카드로 오동작하지 않도록 이스케이프 처리
            String like = "%" + trimmedQ.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        // 동일 시각(밀리초)에 기록된 로그의 페이지 경계 흔들림을 막기 위해 id DESC를 보조 정렬키로 사용
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(pageSize);
        args.add((long) pageNo * pageSize);

        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> {
            Timestamp createdAt = rs.getTimestamp("created_at");
            return new AuditLogResponseDto(
                    rs.getLong("id"),
                    rs.getString("actor"),
                    rs.getString("action"),
                    rs.getString("target"),
                    createdAt == null ? "-" : KST_MINUTE.format(createdAt.toInstant())
            );
        }, args.toArray());
    }
}
