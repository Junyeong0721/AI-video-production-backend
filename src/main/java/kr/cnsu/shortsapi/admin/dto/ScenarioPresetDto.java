package kr.cnsu.shortsapi.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * S03 스튜디오 · S08 관리자 시나리오 프리셋 응답 DTO (v2.31, V9 {@code scenario_presets}).
 *
 * <ul>
 *   <li>연결 화면/API: S03 프리셋 원클릭 채우기 버튼, S08 시나리오 프리셋 관리 목록 → {@code /api/v1/admin/scenario-presets}</li>
 *   <li>연결 서비스/DB: {@code AdminScenarioPresetService} → {@code scenario_presets} 테이블</li>
 *   <li>직렬화 규칙: {@code @JsonInclude(NON_NULL)}로 선택 필드({@code voicePreset}, {@code charPreset} 등)가 {@code null}이면 JSON에서 생략합니다.</li>
 * </ul>
 *
 * @param id                 프리셋 PK
 * @param code               내부 식별 코드 (기본 시드 코드 또는 신규 생성 시 {@code custom-<12자리HEX>})
 * @param label              화면에 표시되는 프리셋 버튼/카드 명칭
 * @param category           분류 코드 ({@code STORY} | {@code DEPT} | {@code ADMISSION} | {@code CUSTOM})
 * @param dept               기본 채움 담당 학과·부서명
 * @param title              기본 채움 영상 제목 예시
 * @param purpose            기본 채움 기획 의도·시나리오 구성(멀티라인)
 * @param durationSec        권장 영상 길이(초: 10, 15, 20, 25, 30 중 하나)
 * @param scriptText         추천 나레이션/대본 예시(멀티라인, 없으면 빈 문자열)
 * @param voicePreset        권장 말투·화자 스타일 안내(선택)
 * @param charPreset         권장 등장인물·복장·배경 안내(선택)
 * @param autoOfficialPhotos 교내 공식 캠퍼스 사진 자동 첨부 여부
 * @param sortOrder          목록 정렬 우선순위(오름차순, 0~9999)
 * @param active             S03 스튜디오 노출 여부({@code false}이면 관리자 화면에서만 표시)
 * @param updatedAt          최근 수정 시각(KST "yyyy-MM-dd HH:mm")
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScenarioPresetDto(
        Long id,
        String code,
        String label,
        String category,
        String dept,
        String title,
        String purpose,
        int durationSec,
        String scriptText,
        String voicePreset,
        String charPreset,
        boolean autoOfficialPhotos,
        List<ScenarioPresetPhotoDto> photos,
        int sortOrder,
        boolean active,
        String updatedAt
) {
    /** 기존 15-인자 호환 생성자 (테스트·기존 호출부 호환 유지). */
    public ScenarioPresetDto(
            Long id, String code, String label, String category, String dept,
            String title, String purpose, int durationSec, String scriptText,
            String voicePreset, String charPreset, boolean autoOfficialPhotos,
            int sortOrder, boolean active, String updatedAt
    ) {
        this(id, code, label, category, dept, title, purpose, durationSec, scriptText,
                voicePreset, charPreset, autoOfficialPhotos, List.of(), sortOrder, active, updatedAt);
    }
}
