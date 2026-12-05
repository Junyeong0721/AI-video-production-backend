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
 * S08 입시 일정 API — 프론트엔드 src/lib/api/admin.ts (Admission Schedules)와 1:1 대응.
 * GET은 홈 화면 D-n 카드용으로 로그인한 모든 사용자에게 열려 있고, 나머지는 관리자 전용입니다.
 */
@RestController
@RequestMapping("/api/v1/admin/schedules")
@RequiredArgsConstructor
public class AdminScheduleController {

    private final AdminScheduleService scheduleService;

    @GetMapping
    public List<AdmissionScheduleResponseDto> list() {
        return scheduleService.list();
    }

    @PostMapping
    public ResponseEntity<AdmissionScheduleResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody AdmissionScheduleRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(scheduleService.create(actorId(jwt), request));
    }

    @PutMapping("/{id}")
    public AdmissionScheduleResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody AdmissionScheduleRequestDto request
    ) {
        return scheduleService.update(actorId(jwt), id, request);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        scheduleService.delete(actorId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
