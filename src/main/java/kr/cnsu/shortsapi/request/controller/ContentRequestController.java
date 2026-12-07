package kr.cnsu.shortsapi.request.controller;

import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import kr.cnsu.shortsapi.common.enums.RequestStatus;
import kr.cnsu.shortsapi.request.dto.BulkDeleteRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.ContentRequestResponseDto;
import kr.cnsu.shortsapi.request.dto.DownloadUrlResponseDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsRequestDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsResponseDto;
import kr.cnsu.shortsapi.request.dto.PartialRegenRequestDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;
import kr.cnsu.shortsapi.request.dto.RequestDocumentDto;
import kr.cnsu.shortsapi.request.dto.RequestProgressResponseDto;
import kr.cnsu.shortsapi.request.dto.RequestUpsertRequestDto;
import kr.cnsu.shortsapi.request.dto.SelectProposalRequestDto;
import kr.cnsu.shortsapi.request.dto.SubmitReviewRequestDto;
import kr.cnsu.shortsapi.request.dto.UpdateProposalRequestDto;
import kr.cnsu.shortsapi.request.dto.UpdateSubtitlesRequestDto;
import kr.cnsu.shortsapi.request.service.ContentRequestService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * S03~S06 영상 요청 · 문서 첨부 · 시안 선택 · 진행 추적 · 검수 REST API.
 * 프론트엔드 src/lib/api/requests.ts 와 1:1 대응합니다.
 */
@RestController
@RequestMapping("/api/v1/requests")
@RequiredArgsConstructor
public class ContentRequestController {

    private static final int MAX_IDEMPOTENCY_LOCKS = 2_000;
    private final ContentRequestService requestService;
    /** 트랜잭션 밖에서 동일 (actorId:Idempotency-Key) 동시 생성 요청을 직렬화해 중복 생성 레이스를 차단합니다. */
    private final Map<String, Object> idempotencyLocks = new ConcurrentHashMap<>();

    @GetMapping
    public List<ContentRequestResponseDto> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String dept,
            @RequestParam(required = false) RequestStatus status,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        return requestService.list(actorId(jwt), q, dept, status, sort, page, size);
    }

    @GetMapping("/{id}")
    public ContentRequestResponseDto getById(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.getById(actorId(jwt), id);
    }

    @PostMapping
    public ResponseEntity<ContentRequestResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody RequestUpsertRequestDto request
    ) {
        Long actorId = actorId(jwt);
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.trim().length() > 128) {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(requestService.create(actorId, request, idempotencyKey));
        }
        String lockKey = actorId + ":" + idempotencyKey.trim();
        if (idempotencyLocks.size() >= MAX_IDEMPOTENCY_LOCKS) {
            idempotencyLocks.clear();
        }
        Object lock = idempotencyLocks.computeIfAbsent(lockKey, k -> new Object());
        try {
            synchronized (lock) {
                return ResponseEntity.status(HttpStatus.CREATED)
                        .body(requestService.create(actorId, request, idempotencyKey));
            }
        } finally {
            idempotencyLocks.remove(lockKey, lock);
        }
    }

    @PutMapping("/{id}")
    public ContentRequestResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody RequestUpsertRequestDto request
    ) {
        return requestService.update(actorId(jwt), id, request);
    }

    @PostMapping("/{id}/duplicate")
    public ResponseEntity<ContentRequestResponseDto> duplicate(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(requestService.duplicate(actorId(jwt), id));
    }

    @DeleteMapping("/bulk")
    public ResponseEntity<Void> bulkDelete(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody BulkDeleteRequestDto request
    ) {
        requestService.bulkDelete(actorId(jwt), request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/cancel")
    public ContentRequestResponseDto cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.cancel(actorId(jwt), id);
    }

    @PostMapping(value = "/{id}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<RequestDocumentDto> uploadDocument(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @RequestPart("file") MultipartFile file
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(requestService.uploadDocument(actorId(jwt), id, file));
    }

    @DeleteMapping("/{id}/documents/{docId}")
    public ResponseEntity<Void> deleteDocument(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String docId
    ) {
        requestService.deleteDocument(actorId(jwt), id, docId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/clarify")
    public ClarifyResponseDto clarify(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody ClarifyRequestDto request
    ) {
        return requestService.clarify(actorId(jwt), id, request);
    }

    @PostMapping("/{id}/proposals")
    public GenerateProposalsResponseDto generateProposals(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody GenerateProposalsRequestDto request
    ) {
        return requestService.generateProposals(actorId(jwt), id, request);
    }

    @PatchMapping("/{id}/proposals/{proposalId}")
    public ProposalVariantDto updateProposal(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String proposalId,
            @Valid @RequestBody UpdateProposalRequestDto request
    ) {
        return requestService.updateProposal(actorId(jwt), id, proposalId, request);
    }

    @PostMapping("/{id}/proposals/{proposalId}/select")
    public ContentRequestResponseDto selectProposal(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String proposalId,
            @RequestBody(required = false) SelectProposalRequestDto request
    ) {
        return requestService.selectProposal(actorId(jwt), id, proposalId, request);
    }

    @GetMapping("/{id}/progress")
    public RequestProgressResponseDto getProgress(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.getProgress(actorId(jwt), id);
    }

    @PostMapping("/{id}/retry")
    public ContentRequestResponseDto retryFailed(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.retryFailed(actorId(jwt), id);
    }

    @PatchMapping("/{id}/versions/{version}/subtitles")
    public ContentRequestResponseDto updateSubtitles(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable int version,
            @Valid @RequestBody UpdateSubtitlesRequestDto request
    ) {
        return requestService.updateSubtitles(actorId(jwt), id, version, request);
    }

    @PostMapping("/{id}/review")
    public ContentRequestResponseDto submitReview(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody SubmitReviewRequestDto request
    ) {
        return requestService.submitReview(actorId(jwt), id, request);
    }

    @PostMapping("/{id}/regenerate")
    public ContentRequestResponseDto requestPartialRegen(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody PartialRegenRequestDto request
    ) {
        return requestService.requestPartialRegen(actorId(jwt), id, request);
    }

    @GetMapping("/{id}/versions/{version}/download")
    public DownloadUrlResponseDto getDownloadUrl(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable int version
    ) {
        return requestService.getDownloadUrl(actorId(jwt), id, version);
    }

    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
