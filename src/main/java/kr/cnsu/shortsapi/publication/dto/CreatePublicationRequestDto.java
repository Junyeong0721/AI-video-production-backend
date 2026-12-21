package kr.cnsu.shortsapi.publication.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.PublicationMode;

/**
 * S07 영상 배포(즉시/예약) 생성 요청 DTO ({@code POST /api/v1/publications}).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드 배포 관리 화면에서 관리자가 검수 승인 완료({@code PUBLISH_PENDING}) 영상을
 *       홈페이지에 즉시 공개하거나 미래 시각으로 예약 등록할 때 전송합니다.</li>
 *   <li>{@link kr.cnsu.shortsapi.publication.service.PublicationService#create}에서 처리되며,
 *       {@code mode == SCHEDULED}일 때만 {@code scheduledAt}이 필수로 검증됩니다.</li>
 * </ul>
 *
 * @param requestId   배포 대상 영상 제작 요청 ID ({@code content_requests.id})
 * @param mode        배포 방식 ({@code IMMEDIATE}: 즉시 공개, {@code SCHEDULED}: 예약 공개)
 * @param scheduledAt 예약 공개 일시 문자열 (KST {@code YYYY-MM-DD HH:mm} 또는 ISO-8601 오프셋 형식, 즉시 배포 시 null 가능)
 */
public record CreatePublicationRequestDto(
        @NotNull Long requestId,
        @NotNull PublicationMode mode,
        @Size(max = 64) String scheduledAt
) {}