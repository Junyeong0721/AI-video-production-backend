package kr.cnsu.shortsapi.trigger.controller;

import jakarta.validation.Valid;
import java.util.List;
import kr.cnsu.shortsapi.request.dto.AutoTriggerRequestDto;
import kr.cnsu.shortsapi.request.dto.AutoTriggerResponseDto;
import kr.cnsu.shortsapi.request.dto.ToggleTriggerRequestDto;
import kr.cnsu.shortsapi.trigger.service.AutoTriggerService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S04 입시 일정 기반 D-n 자동 생성 규칙 관리 REST 컨트롤러({@code /api/v1/triggers})입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>프론트엔드: S04 자동 생성 규칙 관리 화면({@code src/lib/api/requests.ts}의 Triggers API)</li>
 *   <li>서비스: {@link AutoTriggerService} (CRUD, 활성/비활성 토글, 감사 로그 기록)</li>
 *   <li>연계 스케줄러: 등록된 활성 규칙은 {@link kr.cnsu.shortsapi.trigger.scheduler.AutoTriggerScheduler}가 매시 정각(KST) 평가합니다.</li>
 * </ul>
 *
 * <p>권한 규칙:
 * <ul>
 *   <li>모든 엔드포인트는 관리자({@code ADMIN}) 전용이며, 서비스 계층에서 DB 최신 역할 기준 {@code AdminGuard}로 이중 검증합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/triggers")
@RequiredArgsConstructor
public class AutoTriggerController {

    private final AutoTriggerService triggerService;

    /**
     * 등록된 모든 자동 생성 규칙을 최신순(ID 내림차순)으로 조회합니다.
     *
     * @param jwt 인증된 관리자 JWT
     * @return 자동 생성 규칙 응답 DTO 목록
     */
    @GetMapping
    public List<AutoTriggerResponseDto> list(@AuthenticationPrincipal Jwt jwt) {
        return triggerService.list(actorId(jwt));
    }

    /**
     * 새 D-n 자동 생성 규칙을 등록하고 {@code 201 Created}를 반환합니다.
     *
     * @param jwt     인증된 관리자 JWT
     * @param request 규칙명·기준 일정 ID·D-n 오프셋·영상 길이·TTS 음성·활성 여부 DTO
     * @return 생성된 자동 생성 규칙 DTO
     */
    @PostMapping
    public ResponseEntity<AutoTriggerResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody AutoTriggerRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED).body(triggerService.create(actorId(jwt), request));
    }

    /**
     * 기존 자동 생성 규칙의 설정값을 전체 수정합니다.
     *
     * @param jwt     인증된 관리자 JWT
     * @param id      수정할 규칙 ID
     * @param request 수정할 규칙 설정 DTO
     * @return 수정된 자동 생성 규칙 DTO
     */
    @PutMapping("/{id}")
    public AutoTriggerResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody AutoTriggerRequestDto request
    ) {
        return triggerService.update(actorId(jwt), id, request);
    }

    /**
     * 자동 생성 규칙의 활성({@code active}) 여부만 켜거나 끕니다.
     *
     * @param jwt     인증된 관리자 JWT
     * @param id      대상 규칙 ID
     * @param request 전환할 활성 여부 DTO
     * @return 상태가 변경된 자동 생성 규칙 DTO
     */
    @PatchMapping("/{id}/toggle")
    public AutoTriggerResponseDto toggle(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody ToggleTriggerRequestDto request
    ) {
        return triggerService.toggle(actorId(jwt), id, request.active());
    }

    /**
     * 자동 생성 규칙을 삭제하고 {@code 204 No Content}를 반환합니다.
     *
     * @param jwt 인증된 관리자 JWT
     * @param id  삭제할 규칙 ID
     * @return 204 No Content 응답
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        triggerService.delete(actorId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    /** JWT의 {@code sub} 클레임에서 작업자 사용자 PK(Long)를 추출합니다. */
    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
