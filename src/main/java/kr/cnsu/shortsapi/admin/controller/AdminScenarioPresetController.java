package kr.cnsu.shortsapi.admin.controller;

import jakarta.validation.Valid;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.ScenarioPresetDto;
import kr.cnsu.shortsapi.admin.dto.ScenarioPresetRequestDto;
import kr.cnsu.shortsapi.admin.service.AdminScenarioPresetService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * S03 스튜디오 · S08 시나리오 프리셋 API (/api/v1/admin/scenario-presets).
 * - GET: 로그인한 모든 사용자 허용 (일반 사용자는 활성 프리셋만, 관리자는 전체 목록)
 * - POST / PUT / DELETE: 관리자(ADMIN) 전용
 */
@RestController
@RequestMapping("/api/v1/admin/scenario-presets")
@RequiredArgsConstructor
public class AdminScenarioPresetController {

    private final AdminScenarioPresetService presetService;

    @GetMapping
    public List<ScenarioPresetDto> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(name = "activeOnly", defaultValue = "false") boolean activeOnly
    ) {
        return presetService.list(actorId(jwt), activeOnly);
    }

    @PostMapping
    public ResponseEntity<ScenarioPresetDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ScenarioPresetRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(presetService.create(actorId(jwt), request));
    }

    @PutMapping("/{id}")
    public ScenarioPresetDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody ScenarioPresetRequestDto request
    ) {
        return presetService.update(actorId(jwt), id, request);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        presetService.delete(actorId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
