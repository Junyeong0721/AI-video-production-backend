package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * S02 홈 대시보드 요약 카드 및 최근 작업 목록 응답 DTO ({@code GET /api/v1/dashboard/summary}).
 *
 * <p>{@link kr.cnsu.shortsapi.request.controller.DashboardController#summary}에서 반환되며,
 * 로그인 사용자의 권한 범위 내 상태별 건수, 당월 AI API 비용/예산 현황, 최근 제작 요청 목록을 제공합니다.
 *
 * @param generating       현재 AI 파이프라인이 영상을 생성 중인 요청 건수
 * @param reviewPending    생성이 완료되어 검수 대기에 있는 요청 건수
 * @param publishPending   검수 승인을 마치고 배포 대기 중인 요청 건수
 * @param published        공개 배포가 완료된 요청 건수
 * @param failed           파이프라인 오류 등으로 실패 상태인 요청 건수
 * @param monthlySpentUsd  이번 달 누적 AI API 사용 금액(USD)
 * @param monthlyBudgetUsd 관리자 정책에 설정된 이번 달 AI API 예산 한도(USD)
 * @param recentRequests   최근 수정/생성된 제작 요청 요약 목록
 */
public record DashboardSummaryResponseDto(
        long generating,
        long reviewPending,
        long publishPending,
        long published,
        long failed,
        BigDecimal monthlySpentUsd,
        BigDecimal monthlyBudgetUsd,
        List<ContentRequestResponseDto> recentRequests
) {}