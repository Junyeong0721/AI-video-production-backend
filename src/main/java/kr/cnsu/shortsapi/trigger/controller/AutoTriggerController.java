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
 * S04 자동 생성 규칙 API — 프론트엔드 requests.ts (Triggers). 관리자 전용.
 */
@RestController
@RequestMapping("/api/v1/triggers")
@RequiredArgsConstructor
public class AutoTriggerController {

    private final AutoTriggerService triggerService;

    @GetMapping
    public List<AutoTriggerResponseDto> list(@AuthenticationPrincipal Jwt jwt) {
        return triggerService.list(actorId(jwt));
    }

    @PostMapping
    public ResponseEntity<AutoTriggerResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody AutoTriggerRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED).body(triggerService.create(actorId(jwt), request));
    }

    @PutMapping("/{id}")
    public AutoTriggerResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody AutoTriggerRequestDto request
    ) {
        return triggerService.update(actorId(jwt), id, request);
    }

    @PatchMapping("/{id}/toggle")
    public AutoTriggerResponseDto toggle(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody ToggleTriggerRequestDto request
    ) {
        return triggerService.toggle(actorId(jwt), id, request.active());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        triggerService.delete(actorId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
