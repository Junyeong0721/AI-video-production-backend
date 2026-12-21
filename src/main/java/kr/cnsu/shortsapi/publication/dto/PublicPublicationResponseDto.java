package kr.cnsu.shortsapi.publication.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;

/**
 * 비인증 공개 배포 영상 페이지({@code /shorts}, {@code /shorts/{requestId}}) 전용 응답 DTO.
 *
 * <p>시스템 내 역할 및 보안 원칙:
 * <ul>
 *   <li>{@link kr.cnsu.shortsapi.publication.controller.PublicPublicationController}가 반환하며,
 *       프론트엔드 공개 쇼츠 뷰어에서 영상 재생·자막 오버레이·AI 워터마크 표시·공유 링크 구성에 사용합니다.</li>
 *   <li>{@code PUBLISHED} 상태 건만 노출하며, 요청자 개인정보(이메일·이름)·내부 프롬프트·생성 비용·검수 의견은 절대 포함하지 않습니다.</li>
 * </ul>
 *
 * @param publicationId   배포 이력 ID ({@code publications.id})
 * @param requestId       영상 제작 요청 ID ({@code content_requests.id}, 외부 공유 경로의 기본 식별자)
 * @param title           영상 제목
 * @param dept            학과/부서명
 * @param aspectRatio     화면 비율 ({@code 9:16} / {@code 16:9})
 * @param resolution      최종 영상 해상도 ({@code 720p} / {@code 1080p})
 * @param durationSec     영상 길이(초)
 * @param version         공개 중인 영상 버전 번호
 * @param publishedAt     공개 일시 (KST {@code yyyy-MM-dd HH:mm})
 * @param externalUrl     공식 공유 URL
 * @param videoUrl        공개용 HMAC 서명이 포함된 MP4 스트리밍 URL (유효기간 제한)
 * @param thumbnailUrl    공개용 HMAC 서명이 포함된 썸네일 이미지 URL (없으면 null)
 * @param subtitleStyle   적용된 자막 스타일 코드
 * @param cues            플레이어 자막 오버레이/접근성 자막 표시에 사용하는 타임스탬프 자막 큐 목록
 * @param showAiWatermark AI 생성 안내 워터마크 노출 여부 (전역 강제 정책 또는 요청 개별 설정 반영)
 * @param aiWatermarkText 전역 정책에 설정된 AI 워터마크 문구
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
