package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.ProposalCode;

/**
 * S03 Step 3 AI 시안 변형(A/B/C 안 등) DTO.
 *
 * <p>{@code POST /api/v1/requests/{id}/proposals}, {@code PATCH /api/v1/requests/{id}/proposals/{proposalId}},
 * {@link ContentRequestResponseDto#proposals()}에서 사용되며,
 * 하나의 시안 컨셉(톤·제목)과 그에 속한 컷별 장면 목록({@link ProposalSceneDto})을 묶어 표현합니다.
 *
 * @param id     시안 고유 ID (DB {@code proposals} 식별자, 최대 64자)
 * @param code   시안 코드 ({@link ProposalCode}: A, B, C 등)
 * @param name   시안 컨셉 제목 (예: "현장감 중심 캠퍼스 브이로그형", 최대 120자)
 * @param tone   연출 톤앤매너 요약 설명 (최대 200자)
 * @param scenes 이 시안을 구성하는 순차 장면(컷) 목록 (최대 12컷)
 */
public record ProposalVariantDto(
        @Size(max = 64) String id,
        ProposalCode code,
        @Size(max = 120) String name,
        @Size(max = 200) String tone,
        @Size(max = 12) List<@NotNull @Valid ProposalSceneDto> scenes
) {}
