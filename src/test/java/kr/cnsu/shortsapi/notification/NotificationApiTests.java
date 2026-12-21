package kr.cnsu.shortsapi.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;

/**
 * 사용자 알림 API({@code /api/v1/notifications}) 통합 테스트.
 *
 * <p>{@code notifications} 테이블을 기반으로 다음 기능과 보안 경계를 검증한다:
 * <ul>
 *   <li>수신 대상 필터링: 본인 지정({@code target_user_id}), 소속 역할({@code audience_roles_json}), 전체 공지 알림만 노출</li>
 *   <li>읽음 처리: 단건 읽음({@code PATCH /{id}/read}) 및 일괄 읽음({@code POST /read-all})</li>
 *   <li>IDOR 방지: 타 역할/타인 알림 읽음 요청 시 {@code 404 NOTIFICATION_NOT_FOUND} 차단</li>
 *   <li>권한 강등 즉시 반영: 관리자가 요청자로 강등되면 기존 JWT로도 관리자 알림 즉시 비노출</li>
 * </ul>
 */
class NotificationApiTests extends ApiTestSupport {

    /**
     * 요청자가 알림 목록을 조회할 때 본인 대상 알림과 전체 공지 알림만 보이고,
     * 관리자 전용 알림이나 다른 요청자의 개인 알림은 필터링되어 보이지 않는지 검증한다.
     */
    @Test
    void usersSeeOnlyTheirRoleOrPersonalNotifications() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User requester = createUser(UserRole.REQUESTER);
        User otherRequester = createUser(UserRole.REQUESTER);
        Long adminOnly = insert("관리자용 " + tag, "[\"ADMIN\"]", null);
        Long forMe = insert("나에게 " + tag, "[]", requester.getId());
        Long forOther = insert("다른 사람에게 " + tag, "[]", otherRequester.getId());
        Long everyone = insert("모두에게 " + tag, "[]", null);

        String body = mockMvc.perform(get("/api/v1/notifications").header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body).contains("나에게 " + tag, "모두에게 " + tag)
                .doesNotContain("관리자용 " + tag, "다른 사람에게 " + tag);
        assertThat(adminOnly).isNotNull();
        assertThat(forMe).isNotNull();
        assertThat(forOther).isNotNull();
        assertThat(everyone).isNotNull();
    }

    /**
     * 단건 읽음 처리 시 해당 알림만 {@code is_read=true}로 갱신되고,
     * 전체 읽음({@code read-all}) 호출 시 남아 있던 미읽음 알림까지 일괄 읽음 처리되는지 검증한다.
     */
    @Test
    void markReadAndReadAll() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User admin = createUser(UserRole.ADMIN);
        Long first = insert("첫째 " + tag, "[\"ADMIN\"]", null);
        Long second = insert("둘째 " + tag, "[\"ADMIN\"]", null);

        mockMvc.perform(patch("/api/v1/notifications/" + first + "/read").header("Authorization", bearer(admin)))
                .andExpect(status().isNoContent());
        assertThat(isRead(first)).isTrue();
        assertThat(isRead(second)).isFalse();

        mockMvc.perform(post("/api/v1/notifications/read-all").header("Authorization", bearer(admin)))
                .andExpect(status().isNoContent());
        assertThat(isRead(second)).isTrue();
    }

    /**
     * 일반 요청자가 관리자 전용 알림 ID를 지정해 읽음 처리를 시도하면
     * {@code 404 NOTIFICATION_NOT_FOUND}로 차단되고 DB의 {@code is_read} 상태가 유지되는지 검증한다.
     */
    @Test
    void cannotMarkSomeoneElsesNotification() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        Long adminOnly = insert("관리자 전용", "[\"ADMIN\"]", null);

        mockMvc.perform(patch("/api/v1/notifications/" + adminOnly + "/read").header("Authorization", bearer(requester)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
        assertThat(isRead(adminOnly)).isFalse();
    }

    /**
     * 관리자가 일반 요청자로 강등된 직후 기존에 발급받은 관리자 JWT를 그대로 보내더라도,
     * DB의 최신 역할을 기준으로 판단하여 관리자 전용 알림이 즉시 숨겨지는지 검증한다.
     */
    @Test
    void demotedAdminStopsSeeingAdminNotificationsImmediately() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User admin = createUser(UserRole.ADMIN);
        String oldAdminToken = bearer(admin);
        insert("관리자 전용 " + tag, "[\"ADMIN\"]", null);

        // 강등 이후에도 이전 JWT로 관리자 알림이 보이지 않아야 함
        admin.updateProfile(admin.getName(), admin.getDept(), UserRole.REQUESTER);
        userRepository.saveAndFlush(admin);

        String body = mockMvc.perform(get("/api/v1/notifications").header("Authorization", oldAdminToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("관리자 전용 " + tag);
    }

    /** 테스트용 알림 레코드를 {@code notifications} 테이블에 직접 삽입하고 생성된 ID를 반환한다. */
    private Long insert(String message, String rolesJson, Long targetUserId) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO notifications (message, audience_roles_json, target_user_id) VALUES (?, ?::jsonb, ?) RETURNING id",
                Long.class, message, rolesJson, targetUserId);
    }

    /** 지정 알림 ID의 현재 읽음({@code is_read}) 상태를 DB에서 조회한다. */
    private boolean isRead(Long id) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT is_read FROM notifications WHERE id = ?", Boolean.class, id));
    }
}
