package kr.cnsu.shortsapi.publication.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;

/**
 * 비인증 공개 배포 영상 페이지(/shorts/{requestId}) 전용 응답 DTO.
 * - PUBLISHED 상태 건만 노출하며 요청자 개인정보(이메일)·내부 프롬프트·비용·검수 의견은 절대 포함하지 않습니다.
 */
public record PublicPublicationResponseDto(
        Long publicationId,
        Long requestId,
        String title,
        String dept,
        AspectRatioCode aspectRatio,
        VideoResolution resolution,
        int durationSec,
        int version,
        String publishedAt,
        String externalUrl,
        String videoUrl,
        String thumbnailUrl,
        SubtitleStyleCode subtitleStyle,
        List<SubtitleCueDto> cues,
        boolean showAiWatermark,
        String aiWatermarkText
) {}
