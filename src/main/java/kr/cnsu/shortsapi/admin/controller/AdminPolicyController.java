package kr.cnsu.shortsapi.admin.controller;

import jakarta.validation.Valid;
import kr.cnsu.shortsapi.admin.dto.SystemPolicyDto;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S08 시스템 정책 API — 프론트엔드 admin.ts (getPolicyApi / updatePolicyApi).
 * GET은 홈 예산 표시·S03 비용 확인용으로 로그인한 모든 사용자, PUT은 관리자 전용입니다.
 */
@RestController
@RequestMapping("/api/v1/admin/policy")
@RequiredArgsConstructor
public class AdminPolicyController {

    private final AdminPolicyService policyService;

    @GetMapping
    public SystemPolicyDto get() {
        return policyService.get();
    }

    @PutMapping
    public SystemPolicyDto update(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody SystemPolicyDto request) {
        return policyService.update(Long.valueOf(jwt.getSubject()), request);
    }
}
