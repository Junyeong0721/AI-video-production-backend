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
 * S03 제작 스튜디오 · S08 관리자 시나리오 프리셋 API 컨트롤러.
 *
 * <ul>
 *   <li>연결 화면/API: S03 숏폼 제작 요청 프리셋 선택 카드 및 S08 시나리오 프리셋 관리 탭 → {@code /api/v1/admin/scenario-presets}</li>
 *   <li>연결 서비스/DB: {@link AdminScenarioPresetService} → {@code scenario_presets} 테이블(V9 마이그레이션)</li>
 *   <li>접근 제어 규칙:
 *     <ul>
 *       <li>{@code GET}: 로그인한 모든 활성 사용자 허용 (단, 일반 요청자/검수자는 {@code activeOnly} 파라미터와 무관하게 활성 프리셋만 반환)</li>
 *       <li>{@code POST / PUT / DELETE}: 활성 관리자(ADMIN) 전용 + 모든 변경 이력을 감사 로그에 기록</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/scenario-presets")
@RequiredArgsConstructor
public class AdminScenarioPresetController {

    private final AdminScenarioPresetService presetService;

    /**
     * 시나리오 프리셋 목록을 정렬 순서({@code sort_order ASC, id ASC})대로 조회합니다.
     *
     * @param jwt        현재 로그인 사용자 JWT
     * @param activeOnly {@code true}이면 활성화된 프리셋만 조회(비관리자는 서비스 계층에서 강제로 {@code true} 적용)
     */
    @GetMapping
    public List<ScenarioPresetDto> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(name = "activeOnly", defaultValue = "false") boolean activeOnly
    ) {
        return presetService.list(actorId(jwt), activeOnly);
    }

    /**
     * 신규 시나리오 프리셋을 등록합니다. (관리자 전용, 최대 등록 개수 제한 적용)
     */
    @PostMapping
    public ResponseEntity<ScenarioPresetDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ScenarioPresetRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(presetService.create(actorId(jwt), request));
    }

    /**
     * 기존 시나리오 프리셋의 메타데이터·대본·활성 여부를 수정합니다. (관리자 전용)
     */
    @PutMapping("/{id}")
    public ScenarioPresetDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody ScenarioPresetRequestDto request
    ) {
        return presetService.update(actorId(jwt), id, request);
    }

    /**
     * 지정된 시나리오 프리셋을 영구 삭제합니다. (관리자 전용)
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        presetService.delete(actorId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    /** JWT의 표준 {@code sub} 클레임에서 내부 사용자 PK(Long)를 추출합니다. */
    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
