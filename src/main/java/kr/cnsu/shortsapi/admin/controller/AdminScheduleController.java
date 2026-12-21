package kr.cnsu.shortsapi.admin.controller;

import jakarta.validation.Valid;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.AdmissionScheduleRequestDto;
import kr.cnsu.shortsapi.admin.dto.AdmissionScheduleResponseDto;
import kr.cnsu.shortsapi.admin.service.AdminScheduleService;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * S08 입시 일정 관리 API 컨트롤러.
 *
 * <ul>
 *   <li>연결 화면/API: 프론트엔드 {@code src/lib/api/admin.ts}(Admission Schedules) 및 홈 대시보드 D-day 카드 → {@code /api/v1/admin/schedules}</li>
 *   <li>연결 서비스/DB: {@link AdminScheduleService} → {@code admission_schedules} 테이블(자동 생성 규칙 {@code auto_triggers}가 참조)</li>
 *   <li>접근 제어 규칙:
 *     <ul>
 *       <li>{@code GET}: 홈 화면 D-n 일정 표시와 자동 트리거 기준일 선택을 위해 로그인한 모든 사용자에게 개방</li>
 *       <li>{@code POST / PUT / DELETE}: 관리자(ADMIN) 전용. 연결된 {@code auto_triggers}가 존재하면 삭제를 차단합니다.</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/schedules")
@RequiredArgsConstructor
public class AdminScheduleController {

    private final AdminScheduleService scheduleService;

    /**
     * 전체 입시 일정을 기준일자 오름차순으로 조회합니다. (로그인 사용자 전체 허용)
     */
    @GetMapping
    public List<AdmissionScheduleResponseDto> list() {
        return scheduleService.list();
    }

    /**
     * 새 입시 일정을 등록합니다. (관리자 전용)
     */
    @PostMapping
    public ResponseEntity<AdmissionScheduleResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody AdmissionScheduleRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(scheduleService.create(actorId(jwt), request));
    }

    /**
     * 기존 입시 일정의 일정명 또는 기준일자를 수정합니다. (관리자 전용)
     */
    @PutMapping("/{id}")
    public AdmissionScheduleResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody AdmissionScheduleRequestDto request
    ) {
        return scheduleService.update(actorId(jwt), id, request);
    }

    /**
     * 입시 일정을 삭제합니다. (관리자 전용, 연결된 자동 생성 규칙이 있으면 409 CONFLICT 반환)
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        scheduleService.delete(actorId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    /** JWT {@code sub} 클레임에서 요청 관리자 ID를 추출합니다. */
    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
