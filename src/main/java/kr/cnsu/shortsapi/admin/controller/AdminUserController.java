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
 * S08 사용자 계정 관리 API 컨트롤러.
 *
 * <ul>
 *   <li>연결 화면/API: 프론트엔드 S08 사용자 관리 탭({@code src/lib/api/admin.ts} Users) → {@code /api/v1/admin/users}</li>
 *   <li>연결 서비스/DB: {@link AdminUserService} → {@code users} 테이블 및 {@code audit_logs} 테이블</li>
 *   <li>보안 규칙:
 *     <ul>
 *       <li>1차 방어: {@code SecurityConfig}에서 {@code /api/v1/admin/**} 경로를 {@code ADMIN} 역할로 제한</li>
 *       <li>2차 방어: {@link AdminUserService}에서 DB 기준 실시간 활성 관리자 확인, 본인 보호, 마지막 관리자 보호, 토큰 폐기를 수행</li>
 *     </ul>
 *   </li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final AdminUserService adminUserService;

    /** 전체 사용자 계정 목록을 ID 오름차순으로 조회합니다. (관리자 전용) */
    @GetMapping
    public List<UserSummaryResponseDto> list(@AuthenticationPrincipal Jwt jwt) {
        return adminUserService.listUsers(actorId(jwt));
    }

    /**
     * 교내 이메일(@cnsu.ac.kr) 기반 신규 사용자를 생성하고 1회용 임시 비밀번호를 발급합니다.
     */
    @PostMapping
    public ResponseEntity<CreatedUserResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreateUserRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(adminUserService.createUser(actorId(jwt), request));
    }

    /**
     * 사용자의 이름·소속 부서·역할을 수정합니다. 역할 변경 시 대상자의 기존 JWT가 전면 무효화됩니다.
     */
    @PatchMapping("/{id}")
    public UserSummaryResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody UpdateUserRequestDto request
    ) {
        return adminUserService.updateUser(actorId(jwt), id, request);
    }

    /**
     * 계정 활성 상태(ACTIVE ↔ INACTIVE)를 전환합니다. 잠금 상태(LOCKED) 해제는 {@code /unlock}을 사용합니다.
     */
    @PatchMapping("/{id}/status")
    public UserSummaryResponseDto changeStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody UpdateUserStatusRequestDto request
    ) {
        return adminUserService.changeStatus(actorId(jwt), id, request.status());
    }

    /**
     * 로그인 연속 실패로 잠긴(LOCKED) 계정의 잠금을 해제하고 실패 횟수를 초기화합니다.
     */
    @PostMapping("/{id}/unlock")
    public UserSummaryResponseDto unlock(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        return adminUserService.unlock(actorId(jwt), id);
    }

    /**
     * 타 사용자 계정의 비밀번호를 새 1회용 임시 비밀번호로 초기화하고 기존 세션을 모두 폐기합니다.
     */
    @PostMapping("/{id}/reset-password")
    public TempPasswordResponseDto resetPassword(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        return adminUserService.resetPassword(actorId(jwt), id);
    }

    /** JWT {@code sub} 클레임에서 작업 수행 관리자 ID를 추출합니다. */
    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
