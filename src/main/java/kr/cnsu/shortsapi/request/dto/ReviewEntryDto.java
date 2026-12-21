package kr.cnsu.shortsapi.request.dto;

import kr.cnsu.shortsapi.common.enums.RejectReasonCode;
import kr.cnsu.shortsapi.common.enums.ReviewDecision;

/**
 * S06 검수실 검수 이력 단건 응답 DTO.
 *
 * <p>{@link ContentRequestResponseDto#reviews()}에 시간순으로 포함되어,
 * 해당 영상 요청의 각 버전별로 누가 승인·반려했는지와 반려 사유·코멘트를 타임라인으로 표시합니다.
 * DB {@code reviews} 테이블과 대응합니다.
 *
 * @param id           검수 이력 고유 ID
 * @param version      검수 대상이었던 영상 버전 번호 (v1, v2, ...)
 * @param reviewerName 검수를 수행한 담당자 이름
 * @param decision     검수 판정 결과 ({@link ReviewDecision}: 승인 / 반려)
 * @param reasonCode   반려 시 선택한 표준 사유 코드 ({@link RejectReasonCode}, 승인 시 null 가능)
 * @param comment      검수자가 남긴 상세 피드백 코멘트
 * @param createdAt    검수 완료 시각 문자열(KST)
 */
public record ReviewEntryDto(
        String id,
        int version,
        String reviewerName,
        ReviewDecision decision,
        RejectReasonCode reasonCode,
        String comment,
        String createdAt
) {}