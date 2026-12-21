package kr.cnsu.shortsapi.publication;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 영상 배포 관리 API({@code /api/v1/publications}) 통합 테스트.
 *
 * <p>최종 승인({@code PUBLISH_PENDING})된 영상의 배포 목록 조회, 예약 배포, 예약 취소 및 즉시 배포
 * 워크플로와 RBAC 경계를 검증한다:
 * <ul>
 *   <li>권한 경계: {@code REQUESTER}는 목록 조회부터 403 차단, {@code REVIEWER}는 목록 읽기 전용(실행 403), {@code ADMIN}은 전체 허용</li>
 *   <li>예약/취소/즉시 배포: 과거 시각 예약 차단({@code SCHEDULED_AT_IN_PAST}), 취소 시 요청 상태 {@code PUBLISH_PENDING} 복원, 즉시 배포 시 외부 URL 발급</li>
 *   <li>타임존 정규화: UTC ISO 오프셋({@code Z}) 입력을 한국 표준시({@code Asia/Seoul}, KST)로 정확히 변환</li>
 * </ul>
 */
class PublicationApiTests extends ApiTestSupport {

    /** KST(Asia/Seoul) 기준 예약 시각 포맷터({@code yyyy-MM-dd HH:mm}). */
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    // ==========================================================================
    // 1. 역할별 배포 API 접근 제어(RBAC) 검증
    // ==========================================================================

    /**
     * 요청자({@code REQUESTER})는 배포 목록 조회부터 403으로 차단되고,
     * 검수자({@code REVIEWER})는 목록 조회({@code GET})만 허용되며 배포 실행({@code POST})은 403으로 차단되는지 검증한다.
     */
    @Test
    void nonAdminCannotAccessPublications() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        mockMvc.perform(get("/api/v1/publications").header("Authorization", bearer(requester)))
                .andExpect(status().isForbidden());

        // v2.20: 검수자(REVIEWER)는 배포 현황 GET 목록은 읽기 전용으로 열람 가능하지만, 배포 실행 POST는 403 차단
        User reviewer = createUser(UserRole.REVIEWER);
        mockMvc.perform(get("/api/v1/publications").header("Authorization", bearer(reviewer)))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":1,\"mode\":\"IMMEDIATE\"}"))
                .andExpect(status().isForbidden());
    }

    // ==========================================================================
    // 2. 예약·취소·즉시 배포 상태 전이 및 타임존 변환 검증
    // ==========================================================================

    /**
     * {@code PUBLISH_PENDING} 상태 요청에 대해 관리자가 과거 예약 거절({@code 400}) → 미래 예약 생성({@code SCHEDULED}) →
     * 예약 취소({@code CANCELED} 및 요청 {@code PUBLISH_PENDING} 복귀) → 즉시 배포({@code PUBLISHED} 및 외부 URL 발급)를
     * 순서대로 수행하는 전체 생명주기를 검증한다.
     */
    @Test
    void adminCanScheduleCancelAndPublishImmediately() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        User requester = createUser(UserRole.REQUESTER);

        // 배포 대기(PUBLISH_PENDING) 상태의 테스트 요청 생성
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "신축 기숙사 안내",
                                  "dept": "입학홍보처",
                                  "purpose": "기숙사 홍보",
                                  "durationSec": 20,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-25",
                                  "status": "DRAFT"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();
        jdbcTemplate.update("UPDATE content_requests SET status = 'PUBLISH_PENDING' WHERE id = ?", reqId);

        // 과거 시각으로 예약 배포 요청 시 400 SCHEDULED_AT_IN_PAST 거절
        mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"SCHEDULED\",\"scheduledAt\":\"2020-01-01 09:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCHEDULED_AT_IN_PAST"));

        // 미래 시각(3일 뒤 KST) 예약 배포 성공 -> SCHEDULED
        String futureAt = KST_FMT.format(ZonedDateTime.now(ZoneId.of("Asia/Seoul")).plusDays(3));
        MvcResult schedRes = mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"SCHEDULED\",\"scheduledAt\":\"" + futureAt + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SCHEDULED"))
                .andReturn();
        Long pubId = ((Number) JsonPath.read(schedRes.getResponse().getContentAsString(), "$.id")).longValue();

        // 예약 취소 -> 배포 레코드는 CANCELED, 원 요청 상태는 PUBLISH_PENDING으로 복원
        mockMvc.perform(post("/api/v1/publications/" + pubId + "/cancel")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));

        mockMvc.perform(get("/api/v1/requests/" + reqId).header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISH_PENDING"));

        // 즉시 배포 성공 -> PUBLISHED 및 공개 단축 URL(externalUrl) 발급
        mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"IMMEDIATE\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.externalUrl").value("https://ipsi.cnsu.ac.kr/shorts/" + reqId));

        mockMvc.perform(get("/api/v1/publications").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].requestId").value(reqId));
    }

    /**
     * 예약 시각에 UTC 오프셋({@code Z})이 포함된 ISO-8601 문자열이 전달되었을 때
     * 서버가 9시간 시차를 반영해 KST({@code yyyy-MM-dd HH:mm})로 정확히 변환·저장하는지 검증한다.
     */
    @Test
    void scheduledAtWithUtcOffsetConvertsToKstAccurately() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        User requester = createUser(UserRole.REQUESTER);

        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "UTC 타임존 예약 검증",
                                  "dept": "입학홍보처",
                                  "purpose": "ISO 오프셋 파싱 검증",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2029-01-10",
                                  "status": "DRAFT"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();
        jdbcTemplate.update("UPDATE content_requests SET status = 'PUBLISH_PENDING' WHERE id = ?", reqId);

        // 2029-01-10T01:00:00Z -> KST(+9h) 2029-01-10 10:00 으로 정확히 변환되어야 함
        mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"SCHEDULED\",\"scheduledAt\":\"2029-01-10T01:00:00Z\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.scheduledAt").value("2029-01-10 10:00"));
    }
}
