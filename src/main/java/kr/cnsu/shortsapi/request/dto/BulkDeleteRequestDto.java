package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * S04 제작 요청 목록 일괄 삭제 요청 DTO ({@code DELETE /api/v1/requests/bulk}).
 *
 * <p>한 번의 요청으로 과도한 DB/파일 I/O가 발생하지 않도록 최대 50건으로 제한하며,
 * 각 항목의 삭제 권한과 진행 중 상태 여부는 {@code ContentRequestService.bulkDelete}에서 검증합니다.
 *
 * @param ids 삭제할 {@code content_requests} PK 목록 (1~50건, 각 요소 null 불가)
 */
public record BulkDeleteRequestDto(
        @NotEmpty @Size(max = 50) List<@NotNull Long> ids
) {}