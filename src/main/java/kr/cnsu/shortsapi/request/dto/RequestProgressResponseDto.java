package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.RequestStatus;

/**
 * S05 영상 생성 진행 현황 실시간 폴링 응답 DTO ({@code GET /api/v1/requests/{id}/progress}).
 *
 * <p>진행률 화면이 수 초 주기로 폴링할 때 전체 요청 상세({@link ContentRequestResponseDto}) 대신
 * 상태·비용·버전·파이프라인 단계 목록만 경량으로 내려주어 네트워크와 직렬화 부하를 줄입니다.
 *
 * @param id             제작 요청 PK
 * @param status         현재 전체 요청 상태 ({@link RequestStatus})
 * @param totalCostUsd   현재까지 누적된 AI API 비용(USD)
 * @param currentVersion 최신 영상 버전 번호
 * @param updatedAt      최종 상태 갱신 시각 문자열(KST)
 * @param steps          파이프라인 각 단계(대본·TTS·영상 클립·합성 등)의 상세 진행 상태 목록
 */
public record RequestProgressResponseDto(
        Long id,
        RequestStatus status,
        BigDecimal totalCostUsd,
        Integer currentVersion,
        String updatedAt,
        List<StepStateDto> steps
) {}