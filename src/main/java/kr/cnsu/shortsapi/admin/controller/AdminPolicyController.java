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
 * S08 시스템 운영 정책 및 역할별 권한 매트릭스 API 컨트롤러.
 *
 * <ul>
 *   <li>연결 화면/API: 프론트엔드 {@code src/lib/api/admin.ts}({@code getPolicyApi} / {@code updatePolicyApi}) → {@code /api/v1/admin/policy}</li>
 *   <li>사용처:
 *     <ul>
 *       <li>{@code GET}: 홈 대시보드 월 예산 현황, S03 제작 스튜디오 비용 상한/AI 워터마크 안내, 프론트 권한 분기(로그인한 모든 사용자 허용)</li>
 *       <li>{@code PUT}: S08 정책·권한 설정 저장(관리자 전용, 서비스 계층에서 {@code AdminGuard}로 재검증)</li>
 *     </ul>
 *   </li>
 *   <li>연결 서비스/DB: {@link AdminPolicyService} → {@code system_policies} 단일 설정 행({@code id = 1})</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/policy")
@RequiredArgsConstructor
public class AdminPolicyController {

    private final AdminPolicyService policyService;

    /**
     * 현재 적용 중인 시스템 운영 정책(비용 상한·월 예산·AI 기본법 표기·역할별 기능 권한)을 조회합니다.
     *
     * <p>로그인한 모든 역할이 화면 안내 및 권한 분기에 참조할 수 있도록 읽기 권한을 개방합니다.
     */
    @GetMapping
    public SystemPolicyDto get() {
        return policyService.get();
    }

    /**
     * 시스템 운영 정책과 역할별 기능 권한 플래그를 수정합니다. (관리자 전용)
     *
     * <p>요청 DTO의 범위 검증({@code @Valid}) 이후 서비스 계층에서 예산 정합성, 워터마크 문구 필수 여부,
     * 관리자 잠금 방지 정규화 및 감사 로그 기록을 수행합니다.
     */
    @PutMapping
    public SystemPolicyDto update(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody SystemPolicyDto request) {
        return policyService.update(Long.valueOf(jwt.getSubject()), request);
    }
}
