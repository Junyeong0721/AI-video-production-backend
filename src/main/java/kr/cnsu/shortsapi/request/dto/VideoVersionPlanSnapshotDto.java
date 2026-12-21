package kr.cnsu.shortsapi.request.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * DB V8 {@code video_versions.plan_snapshot_json} 컬럼과 1:1 대응하는 버전별 시나리오 불변 스냅샷 DTO (v2.31).
 *
 * <p><b>존재 이유:</b>
 * 사용자가 v1 생성 이후 시안이나 프롬프트를 고쳐 v2·v3를 재생성하더라도, S06 검수실에서
 * 과거 버전(v1)을 열었을 때 "그 버전이 정확히 어떤 제목·대본·컷 구성으로 만들어졌는지"를
 * 원형 그대로 추적·비교할 수 있도록 생성 당시의 기획 상태를 스냅샷으로 보존합니다.
 *
 * @param title        버전 생성 시점의 영상 제목
 * @param dept         요청 학과/부서명
 * @param purpose      제작 목적 요약
 * @param durationSec  목표 영상 길이(초)
 * @param scriptMode   적용된 대본 작성 모드 문자열
 * @param scriptText   사용된 대본 또는 프롬프트 텍스트
 * @param proposalId   채택된 시안 ID
 * @param proposalCode 채택된 시안 코드 문자열 (예: {@code "A"})
 * @param proposalName 채택된 시안 컨셉명
 * @param tone         연출 톤앤매너 요약
 * @param scenes       해당 버전에 사용된 컷별 스냅샷 목록
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VideoVersionPlanSnapshotDto(
        String title,
        String dept,
        String purpose,
        Integer durationSec,
        String scriptMode,
        String scriptText,
        String proposalId,
        String proposalCode,
        String proposalName,
        String tone,
        List<SceneSnapshot> scenes
) {
    /**
     * 버전 생성 시점의 개별 장면(컷) 불변 스냅샷.
     *
     * @param sceneNo        장면 순서 번호 (1부터 시작)
     * @param durationSec    컷 목표 길이(초)
     * @param timeRangeLabel 타임라인 구간 라벨 (예: {@code "00:00~00:05"})
     * @param label          장면 역할/소제목
     * @param narrationKo    당시 사용된 한국어 내레이션
     * @param visualPromptEn 당시 AI 영상 모델에 전달된 영문 비주얼 프롬프트
     * @param photoId        연결된 참조 사진 ID
     * @param bg             폴백 배경색 코드
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SceneSnapshot(
            int sceneNo,
            Integer durationSec,
            String timeRangeLabel,
            String label,
            String narrationKo,
            String visualPromptEn,
            String photoId,
            String bg
    ) {}
}
