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
 * S02 홈 대시보드 요약 API (/api/v1/dashboard/summary).
 */
@RestController
@RequestMapping("/api/v1/dashboard")
@RequiredArgsConstructor
public class DashboardController {

    private final ContentRequestService requestService;

    @GetMapping("/summary")
    public DashboardSummaryResponseDto summary(@AuthenticationPrincipal Jwt jwt) {
        return requestService.dashboardSummary(Long.valueOf(jwt.getSubject()));
    }
}
