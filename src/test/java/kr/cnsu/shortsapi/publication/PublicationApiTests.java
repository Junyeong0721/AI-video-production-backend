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

class PublicationApiTests extends ApiTestSupport {

    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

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

    @Test
    void adminCanScheduleCancelAndPublishImmediately() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        User requester = createUser(UserRole.REQUESTER);

        // Create PUBLISH_PENDING request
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

        // Past schedule rejected
        mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"SCHEDULED\",\"scheduledAt\":\"2020-01-01 09:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCHEDULED_AT_IN_PAST"));

        // Future schedule succeeds -> PUBLISH_SCHEDULED
        String futureAt = KST_FMT.format(ZonedDateTime.now(ZoneId.of("Asia/Seoul")).plusDays(3));
        MvcResult schedRes = mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"SCHEDULED\",\"scheduledAt\":\"" + futureAt + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SCHEDULED"))
                .andReturn();
        Long pubId = ((Number) JsonPath.read(schedRes.getResponse().getContentAsString(), "$.id")).longValue();

        // Cancel scheduled -> publication CANCELED & request reverts to PUBLISH_PENDING
        mockMvc.perform(post("/api/v1/publications/" + pubId + "/cancel")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));

        mockMvc.perform(get("/api/v1/requests/" + reqId).header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISH_PENDING"));

        // Immediate publish succeeds -> PUBLISHED + externalUrl issued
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
