package kr.cnsu.shortsapi.request.controller;

import kr.cnsu.shortsapi.request.dto.DashboardSummaryResponseDto;
import kr.cnsu.shortsapi.request.service.ContentRequestService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S02 홈 대시보드 요약 REST API 컨트롤러 ({@code /api/v1/dashboard/summary}).
 *
 * <p>로그인 직후 진입하는 홈 화면에서 상태별 영상 건수(생성 중·검수 대기·배포 대기·배포 완료·실패),
 * 당월 AI API 누적 지출/예산, 최근 제작 요청 목록을 한 번의 호출로 제공합니다.
 * 실제 권한 범위 필터링과 집계 쿼리는 {@link ContentRequestService#dashboardSummary}에 위임합니다.
 */
@RestController
@RequestMapping("/api/v1/dashboard")
@RequiredArgsConstructor
public class DashboardController {

    private final ContentRequestService requestService;

    /** 현재 로그인 사용자 기준으로 S02 대시보드 요약 카드와 최근 요청 목록을 조회합니다. */
    @GetMapping("/summary")
    public DashboardSummaryResponseDto summary(@AuthenticationPrincipal Jwt jwt) {
        return requestService.dashboardSummary(Long.valueOf(jwt.getSubject()));
    }
}
