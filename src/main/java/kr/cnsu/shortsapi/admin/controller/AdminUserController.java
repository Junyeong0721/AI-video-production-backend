package kr.cnsu.shortsapi.admin.controller;

import jakarta.validation.Valid;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.CreateUserRequestDto;
import kr.cnsu.shortsapi.admin.dto.CreatedUserResponseDto;
import kr.cnsu.shortsapi.admin.dto.TempPasswordResponseDto;
import kr.cnsu.shortsapi.admin.dto.UpdateUserRequestDto;
import kr.cnsu.shortsapi.admin.dto.UpdateUserStatusRequestDto;
import kr.cnsu.shortsapi.admin.service.AdminUserService;
import kr.cnsu.shortsapi.auth.dto.UserSummaryResponseDto;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S08 사용자 관리 API — 프론트엔드 src/lib/api/admin.ts (Users)와 1:1 대응.
 * /api/v1/admin/** 는 SecurityConfig에서 ADMIN 역할만 허용합니다.
 */
@RestController
@RequestMapping("/api/v1/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final AdminUserService adminUserService;

    @GetMapping
    public List<UserSummaryResponseDto> list(@AuthenticationPrincipal Jwt jwt) {
        return adminUserService.listUsers(actorId(jwt));
    }

    @PostMapping
    public ResponseEntity<CreatedUserResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreateUserRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(adminUserService.createUser(actorId(jwt), request));
    }

    @PatchMapping("/{id}")
    public UserSummaryResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody UpdateUserRequestDto request
    ) {
        return adminUserService.updateUser(actorId(jwt), id, request);
    }

    @PatchMapping("/{id}/status")
    public UserSummaryResponseDto changeStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody UpdateUserStatusRequestDto request
    ) {
        return adminUserService.changeStatus(actorId(jwt), id, request.status());
    }

    @PostMapping("/{id}/unlock")
    public UserSummaryResponseDto unlock(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        return adminUserService.unlock(actorId(jwt), id);
    }

    @PostMapping("/{id}/reset-password")
    public TempPasswordResponseDto resetPassword(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        return adminUserService.resetPassword(actorId(jwt), id);
    }

    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
