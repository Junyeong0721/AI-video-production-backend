package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * S03 제작 요청에 첨부된 입시 안내 문서 메타데이터 및 추출 핵심 팩트 DTO.
 *
 * <p>{@code POST /api/v1/requests/{id}/documents} 응답 및 {@link ContentRequestResponseDto#documents()}·
 * {@link RequestUpsertRequestDto#documents()}에서 사용됩니다.
 * 보안상 원본 파일의 서버 저장 경로({@code docs/...})는 노출하지 않고 표시명과 추출된 팩트 문장만 전달합니다.
 *
 * @param id        문서 고유 ID ({@code doc-...}, 최대 64자)
 * @param name      제어문자가 정제된 원본 표시 파일명 (최대 255자)
 * @param sizeLabel 사람이 읽기 쉬운 파일 크기 문자열 (예: {@code "1.4 MB"}, 최대 32자)
 * @param facts     문서 본문에서 자동 추출한 핵심 안내 문장 목록 (최대 30개, 항목당 최대 300자)
 */
public record RequestDocumentDto(
        @Size(max = 64) String id,
        @Size(max = 255) String name,
        @Size(max = 32) String sizeLabel,
        @Size(max = 30) List<@NotBlank @Size(max = 300) String> facts
) {}