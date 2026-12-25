package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 1클릭 학과 시리즈 복제("이 컨셉으로 다른 학과 버전 만들기") 요청 DTO (v5.0).
 *
 * <p>우수 영상의 검증된 스타일(TVCF 템플릿·색보정·자막·BGM·화면비·길이)을 그대로 계승하면서
 * 대상 학과의 공식 DSLR 사진({@code CampusMediaService})과 스토리텔링 DNA({@code CnsuDepartmentDnaCatalog})로
 * 새 초안을 자동 구성합니다.</p>
 */
public record CloneDepartmentRequestDto(
        @NotBlank(message = "복제할 대상 학과를 선택해 주세요.")
        @Size(max = 80, message = "학과명은 80자 이내로 입력해 주세요.")
        String targetDept,
        Boolean autoSwapOfficialPhotos,
        Boolean autoAdaptScript
) {
    public CloneDepartmentRequestDto(String targetDept) {
        this(targetDept, true, true);
    }
}
