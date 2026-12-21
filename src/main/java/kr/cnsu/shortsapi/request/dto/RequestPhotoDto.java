package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.PhotoRole;

/**
 * S03 제작 요청에 첨부된 캠퍼스·학과 사진(또는 공식 샘플 사진) 메타데이터 DTO.
 *
 * <p>Presigned 업로드 완료 후 요청 폼({@link RequestUpsertRequestDto#photos()}),
 * 프롬프트 인터뷰({@link ClarifyRequestDto#photos()}), 시안 생성({@link GenerateProposalsRequestDto#photos()})에
 * 전달되어 AI가 어떤 사진을 어느 장면·역할(배경/주인공/실습실 등)로 쓸지 결정하는 근거가 됩니다.
 * DB {@code request_assets} 테이블과 연동됩니다.
 *
 * @param id          사진 항목 고유 ID (시안 컷의 {@code photoId} 참조 대상, 최대 64자)
 * @param name        표시 파일명 (최대 255자)
 * @param color       이미지 로딩 전/실패 시 사용할 폴백 배경색 코드 (최대 16자)
 * @param imageUrl    사진 접근 URL ({@code /api/v1/files/photos/...} 또는 {@code /samples/campus/...}, 응답 시 서명 부착)
 * @param role        영상 내 사진 활용 역할 ({@link PhotoRole}: 배경·인물 레퍼런스·실습 현장 등)
 * @param sceneTag    사용자가 지정한 희망 배치 장면 태그 (예: {@code "오프닝"}, {@code "실습실"}, 최대 40자)
 * @param description 사진 속 공간·인물·상황에 대한 한국어 설명 (프롬프트 보완·시안 작성 반영, 최대 300자)
 */
public record RequestPhotoDto(
        @Size(max = 64) String id,
        @Size(max = 255) String name,
        @Size(max = 16) String color,
        @Size(max = 2048) String imageUrl,
        PhotoRole role,
        @Size(max = 40) String sceneTag,
        @Size(max = 300) String description
) {
    /** 기존 5-인자 호환 생성자 */
    public RequestPhotoDto(
            String id,
            String name,
            String color,
            String imageUrl,
            PhotoRole role
    ) {
        this(id, name, color, imageUrl, role, null, null);
    }
}
