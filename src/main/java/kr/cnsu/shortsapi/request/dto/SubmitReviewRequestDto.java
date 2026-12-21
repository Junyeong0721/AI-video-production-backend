package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.RejectReasonCode;
import kr.cnsu.shortsapi.common.enums.ReviewDecision;

/**
 * S06 검수실 영상 승인·반려 판정 제출 요청 DTO ({@code POST /api/v1/requests/{id}/review}).
 *
 * <p>검수자(REVIEWER) 또는 관리자(ADMIN)가 생성 완료된 최신 영상 버전을 확인한 뒤
 * 승인({@code APPROVED}) 또는 반려({@code REJECTED}) 결과를 제출할 때 사용합니다.
 * 승인 시 배포 대기 상태로 전이되며, 반려 시 사유 코드와 피드백을 이력({@code reviews})에 남깁니다.
 *
 * @param decision   검수 판정 결과 ({@link ReviewDecision}, 필수)
 * @param reasonCode 반려 시 선택하는 표준 사유 코드 ({@link RejectReasonCode}, 승인 시 null 가능)
 * @param comment    검수 의견 또는 수정 요청 상세 코멘트 (최대 2,000자)
 */
public record SubmitReviewRequestDto(
        @NotNull ReviewDecision decision,
        RejectReasonCode reasonCode,
        @Size(max = 2000) String comment
) {}