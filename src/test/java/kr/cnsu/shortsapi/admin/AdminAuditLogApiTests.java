package kr.cnsu.shortsapi.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;

/**
 * 관리자 감사 로그 조회 API({@code GET /api/v1/admin/audit-logs}) 통합 테스트.
 *
 * <p>관리자 화면의 감사 로그 조회 기능이 다음 규칙을 지키는지 검증한다:
 * <ul>
 *   <li>키워드({@code q}) 검색 시 {@code audit_logs} 테이블에서 최신순({@code created_at DESC})으로 반환</li>
 *   <li>0-based {@code page}/{@code size} 파라미터 기반 페이지네이션 동작</li>
 *   <li>관리자({@link UserRole#ADMIN}) 외 역할({@link UserRole#REVIEWER} 등)의 접근 403 차단</li>
 * </ul>
 */
class AdminAuditLogApiTests extends ApiTestSupport {

    /**
     * 관리자가 키워드로 감사 로그를 검색할 때 최신 기록이 먼저 반환되고 생성 시각이 문자열로 직렬화되는지 검증한다.
     */
    @Test
    void adminSearchesAuditLogsNewestFirst() throws Exception {
        // 병렬·반복 실행 시 다른 테스트의 감사 로그와 섞이지 않도록 고유 마커를 target에 기록
        String marker = "감사-" + UUID.randomUUID().toString().substring(0, 8);
        jdbcTemplate.update("INSERT INTO audit_logs (actor, action, target, created_at) VALUES ('관리자', '옛 작업', ?, NOW() - INTERVAL '1 hour')", marker);
        jdbcTemplate.update("INSERT INTO audit_logs (actor, action, target) VALUES ('관리자', '새 작업', ?)", marker);

        mockMvc.perform(get("/api/v1/admin/audit-logs").param("q", marker)
                        .header("Authorization", bearer(createUser(UserRole.ADMIN))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].action").value("새 작업"))
                .andExpect(jsonPath("$[1].action").value("옛 작업"))
                .andExpect(jsonPath("$[0].createdAt").isString());
    }

    /**
     * 총 3건의 감사 로그에 대해 {@code page=1&size=2}(두 번째 페이지) 요청 시 남은 1건만 정확히 반환되는지 검증한다.
     */
    @Test
    void pageAndSizeWork() throws Exception {
        String marker = "페이지-" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 3; i++) {
            jdbcTemplate.update("INSERT INTO audit_logs (actor, action, target) VALUES ('관리자', '작업', ?)", marker);
        }

        mockMvc.perform(get("/api/v1/admin/audit-logs").param("q", marker).param("page", "1").param("size", "2")
                        .header("Authorization", bearer(createUser(UserRole.ADMIN))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    /**
     * 검수자({@code REVIEWER}) 권한으로는 감사 로그를 열람할 수 없고 {@code 403 Forbidden}으로 차단되는지 검증한다.
     */
    @Test
    void reviewerCannotReadAuditLogs() throws Exception {
        mockMvc.perform(get("/api/v1/admin/audit-logs").header("Authorization", bearer(createUser(UserRole.REVIEWER))))
                .andExpect(status().isForbidden());
    }
}
