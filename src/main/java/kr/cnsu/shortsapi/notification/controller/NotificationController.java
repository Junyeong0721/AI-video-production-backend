package kr.cnsu.shortsapi.notification.controller;

import java.util.List;
import kr.cnsu.shortsapi.admin.dto.NotificationResponseDto;
import kr.cnsu.shortsapi.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 포털 상단 헤더 알림함 REST 컨트롤러({@code /api/v1/notifications})입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>프론트엔드: 상단 종(Bell) 아이콘 알림 드롭다운({@code src/lib/api/admin.ts}의 Notifications API)</li>
 *   <li>서비스: {@link NotificationService} (DB {@code notifications} 테이블 조회·읽음 처리)</li>
 * </ul>
 *
 * <p>핵심 보안 규칙:
 * <ul>
 *   <li>로그인한 모든 활성 사용자({@code REQUESTER} / {@code REVIEWER} / {@code ADMIN})가 호출할 수 있습니다.</li>
 *   <li>사용자의 현재 역할 판별은 발급 시점의 JWT 클레임 대신 DB({@code UserRepository})의 최신 역할을 기준으로 수행해,
 *       권한 변경·회수 직후 타 역할 알림이 노출되지 않도록 보장합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationService notificationService;

    /**
     * 현재 로그인된 사용자가 열람 권한을 가진 최신 알림 목록(최대 100건)을 조회합니다.
     *
     * @param jwt 인증된 사용자의 JWT
     * @return 최신순 알림 응답 DTO 목록
     */
    @GetMapping
    public List<NotificationResponseDto> list(@AuthenticationPrincipal Jwt jwt) {
        return notificationService.listMine(userId(jwt));
    }

    /**
     * 지정된 알림 1건을 읽음 상태로 표시합니다. 본인 열람 권한 밖의 알림 ID이면 404를 반환합니다.
     *
     * @param jwt 인증된 사용자의 JWT
     * @param id  읽음 처리할 알림 ID
     * @return 204 No Content 응답
     */
    @PatchMapping("/{id}/read")
    public ResponseEntity<Void> markRead(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        notificationService.markRead(userId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 현재 사용자가 열람할 수 있는 미읽음 알림을 일괄 읽음 처리합니다.
     *
     * @param jwt 인증된 사용자의 JWT
     * @return 204 No Content 응답
     */
    @PostMapping("/read-all")
    public ResponseEntity<Void> markAllRead(@AuthenticationPrincipal Jwt jwt) {
        notificationService.markAllRead(userId(jwt));
        return ResponseEntity.noContent().build();
    }

    /** JWT의 {@code sub} 클레임에서 사용자 PK(Long)를 추출합니다. */
    private static Long userId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
