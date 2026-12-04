package kr.cnsu.shortsapi.audit.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 감사 로그(audit_logs) 기록. S08 감사 로그 화면에 그대로 보입니다.
 * 호출한 쪽의 트랜잭션 안에서 함께 저장됩니다.
 */
@Service
@RequiredArgsConstructor
public class AuditLogService {

    public static final String SYSTEM_ACTOR = "시스템";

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
                actorId, actor, action, target
        );
    }

    public void recordSystem(String action, String target) {
        record(null, SYSTEM_ACTOR, action, target);
    }
}
