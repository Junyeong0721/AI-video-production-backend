package kr.cnsu.shortsapi.request.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * 생성 완료된 개별 영상 버전(v1, v2, ...) 응답 DTO.
 *
 * <p>{@link ContentRequestResponseDto#versions()}에 포함되어 S06 검수실의 버전 전환 비교 플레이어,
 * 자막 편집기, 버전별 기획 스냅샷 확인에 사용됩니다. DB {@code video_versions} 테이블과 대응하며,
 * {@code videoUrl}·{@code thumbnailUrl}은 응답 직렬화 시점에 {@code MediaUrlSigner}로 단기 만료 서명이 부착됩니다.
 *
 * @param version      버전 번호 (1부터 단조 증가)
 * @param createdAt    해당 버전 생성 완료 시각 문자열(KST)
 * @param videoUrl     완성 영상(MP4/WebM) 스트리밍 URL (HMAC 서명 부착)
 * @param thumbnailUrl 자동 추출된 대표 썸네일(.jpg) URL (HMAC 서명 부착, 미존재 시 null 생략)
 * @param resolution   해당 버전 렌더링 해상도 ({@link VideoResolution})
 * @param cues         해당 버전에 적용된 자막 타임코드 목록
 * @param note         생성 방식·부분 재생성 사유·자막 교정 이력 메모
 * @param planSnapshot 이 버전 생성 시점의 시나리오/컷 구성 불변 스냅샷 (v2.31, 구버전 데이터는 null 생략)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VideoVersionDto(
        int version,
        String createdAt,
        String videoUrl,
        String thumbnailUrl,
        VideoResolution resolution,
        List<SubtitleCueDto> cues,
        String note,
        VideoVersionPlanSnapshotDto planSnapshot
) {
    /** 하위 호환용 6-인자 생성자 (썸네일·기획 스냅샷 없음) */
    public VideoVersionDto(
            int version,
            String createdAt,
            String videoUrl,
            VideoResolution resolution,
            List<SubtitleCueDto> cues,
            String note
    ) {
        this(version, createdAt, videoUrl, null, resolution, cues, note, null);
    }

    /** 하위 호환용 7-인자 생성자 (기획 스냅샷 없음) */
    public VideoVersionDto(
            int version,
            String createdAt,
            String videoUrl,
            String thumbnailUrl,
            VideoResolution resolution,
            List<SubtitleCueDto> cues,
            String note
    ) {
        this(version, createdAt, videoUrl, thumbnailUrl, resolution, cues, note, null);
    }
}