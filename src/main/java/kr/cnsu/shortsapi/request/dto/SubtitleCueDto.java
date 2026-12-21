package kr.cnsu.shortsapi.request.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 영상 버전의 개별 자막 타임코드 항목 DTO (v2.18 실수 초 지원 · v2.31 V8 화자별 {@code speaker} 필드 호환).
 *
 * <p>S06 검수실의 자막 목록 표시({@link VideoVersionDto#cues()})와 $0 자막 교정 요청
 * ({@link UpdateSubtitlesRequestDto#cues()}) 양쪽에서 공용으로 사용되며, DB {@code video_versions.cues_json}에
 * JSON 배열로 저장됩니다. {@code speaker}가 공백/빈 문자열이면 {@code null}로 정규화하고
 * {@code @JsonInclude(NON_NULL)}로 직렬화에서 생략하여 DB V8 체크 제약({@code ck_video_versions_cues})을 항상 만족시킵니다.
 *
 * @param index      자막 순번 (1~60)
 * @param startSec   자막 시작 시각(초, 0.0~3600.0, 실수 초 단위)
 * @param endSec     자막 종료 시각(초, 0.1~3600.0, {@code startSec}보다 커야 함)
 * @param sceneLabel 해당 자막이 속한 장면 라벨 (선택, 최대 60자)
 * @param text       화면에 번인·표시될 실제 자막 텍스트 (필수, 최대 120자)
 * @param speaker    다화자 영상일 때 화자명 라벨 (선택, 최대 30자, 빈 값은 null 정규화)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubtitleCueDto(
        @Min(1) @Max(60) int index,
        @DecimalMin("0.0") @DecimalMax("3600.0") double startSec,
        @DecimalMin("0.1") @DecimalMax("3600.0") double endSec,
        @Size(max = 60) String sceneLabel,
        @NotBlank @Size(max = 120) String text,
        @Size(max = 30) String speaker
) {
    /** 하위 호환용 5-인자 생성자 (단일 화자 기본값 {@code speaker = null}) */
    public SubtitleCueDto(int index, double startSec, double endSec, String sceneLabel, String text) {
        this(index, startSec, endSec, sceneLabel, text, null);
    }

    /**
     * 화자명 입력을 앞뒤 공백 제거 및 30자 절단 처리하며, 빈 문자열은 {@code null}로 정규화합니다.
     * V8 {@code ck_video_versions_cues} DB 체크 제약 위반을 방지하기 위해 저장 전 항상 호출됩니다.
     */
    public static String normalizeSpeaker(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 30 ? trimmed.substring(0, 30) : trimmed;
    }
}