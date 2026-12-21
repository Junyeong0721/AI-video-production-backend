package kr.cnsu.shortsapi.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/**
 * 입시 일정({@code admission_schedules}) 기반 영상 자동 생성 규칙({@code auto_triggers}) API의
 * CRUD·활성화 토글·입력 유효성 검증·관리자 RBAC·감사 로그 기록을 검증하는 통합 테스트.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>컨트롤러/서비스: {@code AutoTriggerController}({@code /api/v1/triggers}), {@code AutoTriggerService}</li>
 *   <li>DB 테이블: {@code admission_schedules}, {@code auto_triggers}, {@code audit_logs}</li>
 * </ul>
 */
class AutoTriggerApiTests extends ApiTestSupport {

    // ==========================================================================
    // 1. 관리자 자동 생성 규칙 CRUD · 토글 · 감사 로그 검증
    // ==========================================================================

    /**
     * 관리자가 자동 생성 규칙을 생성 → 수정 → 비활성화 토글 → 목록 조회 → 삭제하는 전체 수명주기를 수행하고,
     * 각 변경 행위(4건 이상)가 {@code audit_logs}에 누락 없이 기록되는지 검증한다.
     */
    @Test
    void adminCreatesUpdatesTogglesAndDeletesTrigger() throws Exception {
        String admin = bearer(createUser(UserRole.ADMIN));
        Long scheduleId = anySchedule();

        String body = mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("수시 1차 D-7", scheduleId, 7, 20)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.scheduleId").value(scheduleId))
                .andExpect(jsonPath("$.durationSec").value(20))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.lastTriggeredAt").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        Integer id = JsonPath.read(body, "$.id");

        mockMvc.perform(put("/api/v1/triggers/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("수시 1차 D-3", scheduleId, 3, 30)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offsetDays").value(3))
                .andExpect(jsonPath("$.durationSec").value(30));

        mockMvc.perform(patch("/api/v1/triggers/" + id + "/toggle").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        mockMvc.perform(get("/api/v1/triggers").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id));

        mockMvc.perform(delete("/api/v1/triggers/" + id).header("Authorization", admin))
                .andExpect(status().isNoContent());

        Integer audits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action LIKE '자동 생성 규칙%' AND target LIKE '수시 1차 D-%'",
                Integer.class);
        assertThat(audits).isGreaterThanOrEqualTo(4);
    }

    // ==========================================================================
    // 2. 입력 유효성 검증 · 비관리자 RBAC 차단 · 미존재 404 검증
    // ==========================================================================

    /**
     * 방어 대상 결함: 지원하지 않는 영상 길이(예: 22초 → {@code INVALID_DURATION}),
     * 존재하지 않는 입시 일정 참조({@code SCHEDULE_NOT_FOUND}), 허용 범위를 벗어난 D-day 오프셋(100일 → {@code VALIDATION_FAILED})이
     * 잘못된 스케줄 규칙으로 저장되어 배치 실행 시 장애를 유발하는 것을 400 응답으로 사전 차단한다.
     */
    @Test
    void validation() throws Exception {
        String admin = bearer(createUser(UserRole.ADMIN));

        mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("길이 오류", anySchedule(), 7, 22)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DURATION"));

        mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("일정 없음", 999999999L, 7, 20)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCHEDULE_NOT_FOUND"));

        mockMvc.perform(post("/api/v1/triggers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("D-100", anySchedule(), 100, 20)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    /**
     * 방어 대상 공격: 관리자 권한이 없는 일반 요청자({@code REQUESTER})가 자동 생성 규칙 목록에 접근하는
     * 수직 권한 상승 시도를 HTTP 403(Forbidden)으로 차단하는지 검증한다.
     */
    @Test
    void nonAdminCannotUseTriggers() throws Exception {
        mockMvc.perform(get("/api/v1/triggers").header("Authorization", bearer(createUser(UserRole.REQUESTER))))
                .andExpect(status().isForbidden());
    }

    /**
     * 존재하지 않는 자동 생성 규칙 ID 삭제 요청 시 500 대신 404({@code TRIGGER_NOT_FOUND})를 반환하는지 검증한다.
     */
    @Test
    void unknownTriggerIs404() throws Exception {
        mockMvc.perform(delete("/api/v1/triggers/999999999").header("Authorization", bearer(createUser(UserRole.ADMIN))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRIGGER_NOT_FOUND"));
    }

    // ==========================================================================
    // 3. 테스트 픽스처 생성 헬퍼
    // ==========================================================================

    /**
     * 테스트용 입시 일정 레코드를 {@code admission_schedules} 테이블에 직접 삽입하고 생성된 ID를 반환한다.
     */
    private Long anySchedule() {
        return jdbcTemplate.queryForObject(
                "INSERT INTO admission_schedules (name, base_date) VALUES ('테스트 일정', DATE '2027-03-01') RETURNING id",
                Long.class);
    }

    /**
     * 자동 생성 규칙 생성/수정 API 호출용 JSON 요청 본문 문자열을 조립한다.
     */
    private static String json(String name, Long scheduleId, int offsetDays, int durationSec) {
        return "{\"name\":\"" + name + "\",\"scheduleId\":" + scheduleId + ",\"offsetDays\":" + offsetDays
                + ",\"durationSec\":" + durationSec + ",\"ttsVoice\":\"ko_female_bright\",\"active\":true}";
    }
}
