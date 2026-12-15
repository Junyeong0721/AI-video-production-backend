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
 * 감사 로그(audit_logs) 기록·조회. S08 감사 로그 화면에 그대로 보입니다.
 * 기록은 호출한 쪽의 트랜잭션 안에서 함께 저장됩니다.
 */
@Service
@RequiredArgsConstructor
public class AuditLogService {

    public static final String SYSTEM_ACTOR = "시스템";
    private static final int MAX_PAGE_SIZE = 500;
    private static final DateTimeFormatter KST_MINUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate jdbcTemplate;

    /**
     * @param actorId 작업한 사용자 id (시스템 작업이면 null)
     * @param actor   화면에 보일 작업자 이름
     * @param action  예: "계정 잠금 해제"
     * @param target  예: "박서윤 (requester@cnsu.ac.kr)"
     */
    public void record(Long actorId, String actor, String action, String target) {
        jdbcTemplate.update(
                "INSERT INTO audit_logs (actor_id, actor, action, target) VALUES (?, ?, ?, ?)",
                actorId,
                truncate(actor, 60),
                truncate(action, 100),
                truncate(target, 200)
        );
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    public void recordSystem(String action, String target) {
        record(null, SYSTEM_ACTOR, action, target);
    }

    /**
     * 최신순 조회. q가 있으면 작업자·작업·대상에서 찾습니다. page는 0부터 시작합니다.
     */
    public List<AuditLogResponseDto> search(String q, Integer page, Integer size) {
        int pageSize = size == null || size < 1 ? 100 : Math.min(size, MAX_PAGE_SIZE);
        int pageNo = page == null || page < 0 ? 0 : Math.min(page, 500);

        StringBuilder sql = new StringBuilder("SELECT id, actor, action, target, created_at FROM audit_logs");
        List<Object> args = new ArrayList<>();
        if (q != null && !q.isBlank()) {
            if (q.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER",
                        "검색어에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.");
            }
            String trimmedQ = q.trim();
            if (trimmedQ.length() > 100) {
                trimmedQ = trimmedQ.substring(0, 100);
            }
            sql.append(" WHERE actor ILIKE ? ESCAPE '\\' OR action ILIKE ? ESCAPE '\\' OR target ILIKE ? ESCAPE '\\'");
            String like = "%" + trimmedQ.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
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
