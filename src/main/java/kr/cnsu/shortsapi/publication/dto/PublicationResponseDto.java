package kr.cnsu.shortsapi.publication.dto;

import kr.cnsu.shortsapi.common.enums.PublicationChannel;
import kr.cnsu.shortsapi.common.enums.PublicationMode;
import kr.cnsu.shortsapi.common.enums.PublicationStatus;

/**
 * S07 관리자/검수자용 배포 이력 응답 DTO ({@code /api/v1/publications/**}).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>DB {@code publications} 테이블 한 행을 프론트엔드 배포 현황 테이블(`src/lib/api/publications.ts`)에
 *       표시하기 좋게 변환한 레코드입니다.</li>
 *   <li>{@code scheduledAt}과 {@code publishedAt}은 한국 표준시(KST) {@code yyyy-MM-dd HH:mm} 문자열로 포맷됩니다.</li>
 * </ul>
 *
 * @param id           배포 이력 고유 ID ({@code publications.id})
 * @param requestId    연결된 영상 제작 요청 ID ({@code content_requests.id})
 * @param requestTitle 배포 당시 영상 요청 제목 스냅샷
 * @param dept         요청 학과/부서명
 * @param channel      배포 채널 ({@code HOMEPAGE}, {@code YOUTUBE}, {@code INSTAGRAM})
 * @param mode         배포 방식 ({@code IMMEDIATE}, {@code SCHEDULED})
 * @param scheduledAt  예약 공개 예정 시각 (KST {@code yyyy-MM-dd HH:mm}, 즉시 배포 시 null)
 * @param publishedAt  실제 공개 완료 시각 (KST {@code yyyy-MM-dd HH:mm}, 미공개 시 null)
 * @param status       현재 배포 상태 ({@code SCHEDULED}, {@code PUBLISHED}, {@code FAILED}, {@code CANCELED})
 * @param externalUrl  공개 뷰어/외부 채널 접속 URL (공개 완료 후 설정)
 */
public record PublicationResponseDto(
        Long id,
        Long requestId,
        String requestTitle,
        String dept,
        PublicationChannel channel,
        PublicationMode mode,
        String scheduledAt,
        String publishedAt,
        PublicationStatus status,
        String externalUrl
) {}