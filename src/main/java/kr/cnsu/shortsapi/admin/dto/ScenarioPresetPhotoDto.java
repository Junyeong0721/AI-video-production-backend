package kr.cnsu.shortsapi.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Size;

/**
 * 시나리오 프리셋에 개별 첨부되는 맞춤 참조 사진 DTO (v2.36, V11 {@code scenario_presets.preset_photos_json}).
 *
 * <ul>
 *   <li>허용 출처: 교내 내장 샘플({@code /samples/campus/...}) 또는 관리자가 직접 업로드한
 *       로컬 사진({@code /api/v1/files/photos/...}). 외부 URL·경로 순회는 서비스 계층에서 차단합니다.</li>
 *   <li>저장·응답 규칙: DB에는 서명 쿼리({@code ?exp=...&sig=...})를 제거한 정규 경로만 저장하고,
 *       조회 응답 시 {@code MediaUrlSigner}로 유효한 단기 서명 URL을 동적 발급합니다.</li>
 * </ul>
 *
 * @param name        표시 파일명 (예: "충남도립대 본관·학생회관 (여름 항공).jpg", 최대 120자)
 * @param imageUrl    정규 또는 서명된 사진 경로 (최대 500자)
 * @param sceneTag    장면 역할 태그 ({@code CAMPUS_AERIAL} | {@code CLASSROOM_LAB} | {@code FACILITY} | {@code CHARACTER} | {@code EVENT})
 * @param description AI 기획 코치·시안 매핑용 사진 한 줄 설명 (최대 240자)
 * @param color       이미지 로딩 전 표시할 대표 배경색 Hex (선택, 기본 "#1B365D")
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScenarioPresetPhotoDto(
        @Size(max = 120, message = "사진 이름은 120자 이내로 입력해 주세요.")
        String name,

        @Size(max = 500, message = "사진 경로가 너무 깁니다.")
        String imageUrl,

        @Size(max = 30, message = "장면 역할 태그가 너무 깁니다.")
        String sceneTag,

        @Size(max = 240, message = "사진 설명은 240자 이내로 입력해 주세요.")
        String description,

        @Size(max = 20, message = "대표 색상 값이 올바르지 않습니다.")
        String color
) {}
