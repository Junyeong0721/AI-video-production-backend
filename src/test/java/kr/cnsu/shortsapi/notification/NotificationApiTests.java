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

class NotificationApiTests extends ApiTestSupport {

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

    @Test
    void cannotMarkSomeoneElsesNotification() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        Long adminOnly = insert("관리자 전용", "[\"ADMIN\"]", null);

        mockMvc.perform(patch("/api/v1/notifications/" + adminOnly + "/read").header("Authorization", bearer(requester)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
        assertThat(isRead(adminOnly)).isFalse();
    }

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

    private Long insert(String message, String rolesJson, Long targetUserId) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO notifications (message, audience_roles_json, target_user_id) VALUES (?, ?::jsonb, ?) RETURNING id",
                Long.class, message, rolesJson, targetUserId);
    }

    private boolean isRead(Long id) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT is_read FROM notifications WHERE id = ?", Boolean.class, id));
    }
}
