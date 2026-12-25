package kr.cnsu.shortsapi.request.controller;

import jakarta.validation.Valid;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.RequestStatus;
import kr.cnsu.shortsapi.request.dto.BulkDeleteRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyRequestDto;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.CloneDepartmentRequestDto;
import kr.cnsu.shortsapi.request.dto.ContentRequestResponseDto;
import kr.cnsu.shortsapi.request.dto.DownloadUrlResponseDto;
import kr.cnsu.shortsapi.request.dto.ExportAspectRequestDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsRequestDto;
import kr.cnsu.shortsapi.request.dto.GenerateProposalsResponseDto;
import kr.cnsu.shortsapi.request.dto.PartialRegenRequestDto;
import kr.cnsu.shortsapi.request.dto.ProposalAppealAuditResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalStoryBoostResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;
import kr.cnsu.shortsapi.request.dto.RecomposeMotionRequestDto;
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
 * S03~S06 영상 제작 요청 · 문서 첨부 · 프롬프트 보완 인터뷰 · 시안 생성/선택 · 진행 추적 · 검수 REST API 컨트롤러.
 *
 * <p><b>전체 시스템에서의 역할 및 연결 구성요소:</b>
 * <ul>
 *   <li>프론트엔드 {@code src/lib/api/requests.ts}와 1:1로 대응하는 핵심 업무 엔드포인트입니다.</li>
 *   <li>모든 엔드포인트는 Spring Security JWT({@code @AuthenticationPrincipal Jwt})에서 요청자 ID({@code sub})를 추출해
 *       {@link ContentRequestService}로 위임하며, 역할 권한 및 본인 소유 여부 검증은 서비스 계층에서 일관 수행합니다.</li>
 *   <li>요청 생성({@code POST /api/v1/requests})은 네트워크 재시도·더블클릭으로 인한 중복 요청 생성을 막기 위해
 *       고정 크기 스트라이프 락({@link #idempotencyLockStripes})으로 동일 {@code (actorId:Idempotency-Key)} 동시 호출을 직렬화합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/requests")
@RequiredArgsConstructor
public class ContentRequestController {

    // ==========================================================================
    // 1. 멱등성 스트라이프 락 및 의존성
    // ==========================================================================

    /**
     * 동시 중복 생성 직렬화를 위한 고정 스트라이프 락 개수.
     * {@code ConcurrentHashMap<String, Object>} 기반 동적 락 맵 대신 고정 배열(256개)을 쓰는 이유는,
     * 사용이 끝난 키를 {@code remove()}/{@code clear()}하는 순간 다른 스레드가 새 락 객체를 잡아
     * 동시 진입하는 레이스 컨디션과 메모리 무한 증가를 원천 차단하기 위함입니다.
     */
    private static final int IDEMPOTENCY_LOCK_STRIPES = 256;
    private final ContentRequestService requestService;
    /** 고정 크기 스트라이프 락으로 동일 (actorId:Idempotency-Key) 동시 생성 요청을 직렬화해 clear()/remove() 레이스를 차단합니다. */
    private final Object[] idempotencyLockStripes = createLockStripes(IDEMPOTENCY_LOCK_STRIPES);

    private static Object[] createLockStripes(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    // ==========================================================================
    // 2. 영상 제작 요청 CRUD · 복제 · 일괄 삭제 · 취소 (S02 / S03 / S04)
    // ==========================================================================

    /**
     * S04 제작 요청 목록 조회 (검색어, 부서, 상태 필터, 정렬, 페이지네이션 지원).
     * 일반 요청자는 본인/허용 범위 요청만, 관리자/검수자는 정책에 따른 전체 목록을 조회합니다.
     */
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

    /** S03/S05/S06 상세 조회: 첨부 문서·사진·시안·파이프라인 단계·영상 버전·검수 이력을 모두 포함해 반환합니다. */
    @GetMapping("/{id}")
    public ContentRequestResponseDto getById(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.getById(actorId(jwt), id);
    }

    /**
     * S03 신규 영상 제작 요청 생성 (초안 저장 또는 제작 시작).
     *
     * <p>{@code Idempotency-Key} 헤더가 유효하게 전달되면 {@code actorId:key} 해시 기반 스트라이프 락을 획득한 뒤
     * {@link ContentRequestService#create}를 호출하여, 동시에 들어온 중복 재시도가 DB에 2건 생성되는 현상을 방지합니다.
     */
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
        // Math.floorMod로 hashCode()가 Integer.MIN_VALUE 또는 음수일 때도 항상 0~255 안전 인덱스 보장
        Object lock = idempotencyLockStripes[Math.floorMod(lockKey.hashCode(), IDEMPOTENCY_LOCK_STRIPES)];
        synchronized (lock) {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(requestService.create(actorId, request, idempotencyKey));
        }
    }

    /** S03 제작 요청 수정 (초안·시안 선택 전 단계의 기본 정보·옵션·사진·시안 정보 갱신). */
    @PutMapping("/{id}")
    public ContentRequestResponseDto update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody RequestUpsertRequestDto request
    ) {
        return requestService.update(actorId(jwt), id, request);
    }

    /** S04 기존 제작 요청 복제: 이전 입시 홍보 설정·프롬프트·소재를 복사해 새 초안 요청을 생성합니다. */
    @PostMapping("/{id}/duplicate")
    public ResponseEntity<ContentRequestResponseDto> duplicate(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(requestService.duplicate(actorId(jwt), id));
    }

    /** v5.0 1클릭 학과 시리즈 복제("이 컨셉으로 다른 학과 버전 만들기"): 우수 영상 스타일 유지 + 대상 학과 공식 사진·DNA 자동 치환. */
    @PostMapping("/{id}/clone-for-department")
    public ResponseEntity<ContentRequestResponseDto> cloneForDepartment(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody CloneDepartmentRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(requestService.cloneForDepartment(actorId(jwt), id, request));
    }

    /** S04 선택된 다건 제작 요청 일괄 삭제 (최대 50건, 연관 로컬 미디어 정리 포함). */
    @DeleteMapping("/bulk")
    public ResponseEntity<Void> bulkDelete(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody BulkDeleteRequestDto request
    ) {
        requestService.bulkDelete(actorId(jwt), request);
        return ResponseEntity.noContent().build();
    }

    /** S05 진행 중인 영상 생성 요청 취소 (파이프라인 중단 신호 및 상태 전이). */
    @PostMapping("/{id}/cancel")
    public ContentRequestResponseDto cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.cancel(actorId(jwt), id);
    }

    // ==========================================================================
    // 3. 입시 안내 문서 첨부 · 삭제 (S03 Step 1)
    // ==========================================================================

    /**
     * S03 Step 1 입시 안내 문서(PDF · DOCX · HWP · HWPX · TXT · MD) 첨부.
     * 스토리지 서비스에서 매직바이트·ZIP-Bomb 검증 후 본문 텍스트와 핵심 팩트 문장을 자동 추출합니다.
     */
    @PostMapping(value = "/{id}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<RequestDocumentDto> uploadDocument(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @RequestPart("file") MultipartFile file
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(requestService.uploadDocument(actorId(jwt), id, file));
    }

    /** S03 Step 1 첨부 문서 단건 삭제 (DB 메타데이터 및 로컬 {@code docs/} 파일 함께 정리). */
    @DeleteMapping("/{id}/documents/{docId}")
    public ResponseEntity<Void> deleteDocument(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String docId
    ) {
        requestService.deleteDocument(actorId(jwt), id, docId);
        return ResponseEntity.noContent().build();
    }

    // ==========================================================================
    // 4. AI 프롬프트 보완 인터뷰 · 시안 생성/수정/선택 (S03 Step 2~3)
    // ==========================================================================

    /**
     * S03 Step 2 다중 턴 프롬프트 보완 인터뷰.
     * 첨부 문서·사진·현재 대화 내역을 분석해 부족한 기획 슬롯(10개 체크리스트)과 맞춤 보완 질문을 반환합니다.
     */
    @PostMapping("/{id}/clarify")
    public ClarifyResponseDto clarify(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody ClarifyRequestDto request
    ) {
        return requestService.clarify(actorId(jwt), id, request);
    }

    /** S03 Step 3 AI 시안(A/B/C 안 등) 생성 요청: 시나리오·장면별 내레이션·영문 영상 프롬프트를 생성합니다. */
    @PostMapping("/{id}/proposals")
    public GenerateProposalsResponseDto generateProposals(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody GenerateProposalsRequestDto request
    ) {
        return requestService.generateProposals(actorId(jwt), id, request);
    }

    /** S03 Step 3 시안 편집: 사용자가 특정 시안의 컷별 한국어 내레이션·영문 비주얼 프롬프트·매핑 사진을 수정합니다. */
    @PatchMapping("/{id}/proposals/{proposalId}")
    public ProposalVariantDto updateProposal(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String proposalId,
            @Valid @RequestBody UpdateProposalRequestDto request
    ) {
        return requestService.updateProposal(actorId(jwt), id, proposalId, request);
    }

    /** v6.0 Step 3 결제 전 $0 Pre-Flight 수험생·공모전 심사위원 스토리 사전 진단. */
    @PostMapping("/{id}/proposals/{proposalId}/audit-appeal")
    public ProposalAppealAuditResponseDto auditProposalAppeal(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String proposalId
    ) {
        return requestService.auditProposalAppeal(actorId(jwt), id, proposalId);
    }

    /** v6.0 Step 3 결제 전 $0 1클릭 대상급 스토리 자동 강화 (심사 피드백 반영 리라이트 + 전/후 점수 비교). */
    @PostMapping("/{id}/proposals/{proposalId}/boost-story")
    public ProposalStoryBoostResponseDto boostProposalStory(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String proposalId
    ) {
        return requestService.boostProposalStory(actorId(jwt), id, proposalId);
    }

    /** S03 Step 3 최종 시안 확정 및 AI 영상 생성 파이프라인(대본→TTS→클립→합성) 착수. */
    @PostMapping("/{id}/proposals/{proposalId}/select")
    public ContentRequestResponseDto selectProposal(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable String proposalId,
            @Valid @RequestBody(required = false) SelectProposalRequestDto request
    ) {
        return requestService.selectProposal(actorId(jwt), id, proposalId, request);
    }

    // ==========================================================================
    // 5. 파이프라인 진행 추적 · 재시도 · 검수 · 자막 교정 · 부분 재생성 · 다운로드 (S05 / S06)
    // ==========================================================================

    /** S05 실시간 진행률 폴링용 경량 응답: 현재 상태, 누적 비용, 버전, 단계별 진행 로그만 반환합니다. */
    @GetMapping("/{id}/progress")
    public RequestProgressResponseDto getProgress(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.getProgress(actorId(jwt), id);
    }

    /** S05 실패한 파이프라인 단계부터 재시도합니다. */
    @PostMapping("/{id}/retry")
    public ContentRequestResponseDto retryFailed(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return requestService.retryFailed(actorId(jwt), id);
    }

    /**
     * S06 검수실 $0 자막 교정·스타일 전환·음성 싱크 정렬·공식 엔딩카드 토글.
     * 외부 유료 AI 모델을 재호출하지 않고 클린 마스터({@code *-raw.mp4})에 FFmpeg 재합성만 수행합니다.
     */
    @PatchMapping("/{id}/versions/{version}/subtitles")
    public ContentRequestResponseDto updateSubtitles(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable int version,
            @Valid @RequestBody UpdateSubtitlesRequestDto request
    ) {
        return requestService.updateSubtitles(actorId(jwt), id, version, request);
    }

    /**
     * S06 검수실 $0 TVCF 모션그래픽·자막·SFX 즉시 재합성 (Step 2).
     * Kling AI를 재호출하지 않고 클린 마스터({@code *-raw.mp4}) + 캐시된 RVM 인물 매트({@code *-matte.mp4}) 위에서
     * Remotion 키네틱 타이포·9종 ASS 자막·방송 SFX·엔딩카드만 약 10~15초 만에 다시 합성합니다.
     */
    @PostMapping("/{id}/versions/{version}/recompose-motion")
    public ContentRequestResponseDto recomposeMotion(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable int version,
            @Valid @RequestBody RecomposeMotionRequestDto request
    ) {
        return requestService.recomposeMotion(actorId(jwt), id, version, request);
    }

    /**
     * v5.0 S06 검수실 $0 1클릭 멀티포맷 마스터 변환 ({@code 16:9 ↔ 9:16}).
     * Kling 재결제 없이 RVM 인물 중심 스마트 크롭 / 시네마 블러 배경 + 대상 비율 Remotion/ASS로 새 버전을 즉시 생성합니다.
     */
    @PostMapping("/{id}/versions/{version}/export-aspect")
    public ContentRequestResponseDto exportAspectRatio(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable int version,
            @Valid @RequestBody ExportAspectRequestDto request
    ) {
        return requestService.exportAspectRatio(actorId(jwt), id, version, request);
    }

    /**
     * S06 검수실 $0 온디맨드 AI 음성(Whisper/scdet) + 화면(RTX 4090 qwen2.5vl:7b) 정밀 품질 검수 실행.
     * 완성된 MP4의 음성 발화·시각 컷·깨진 배경 문자·자막 가독성을 즉시 진단해 {@code speech_qa_json}에 저장합니다.
     */
    @PostMapping("/{id}/versions/{version}/run-qa")
    public ContentRequestResponseDto runVersionQa(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable int version
    ) {
        return requestService.runVersionQa(actorId(jwt), id, version);
    }

    /** S06 검수 결과 제출 (승인 {@code APPROVED} 또는 반려 {@code REJECTED} + 사유 코드·코멘트 기록). */
    @PostMapping("/{id}/review")
    public ContentRequestResponseDto submitReview(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody SubmitReviewRequestDto request
    ) {
        return requestService.submitReview(actorId(jwt), id, request);
    }

    /**
     * S06 검수실 부분 재생성 또는 1차→2차 텍스트 수정 지시 기반 연속 재생성 요청.
     * 특정 컷/자막/음성/전체 재렌더링을 수행해 새 버전({@code currentVersion + 1})을 생성합니다.
     */
    @PostMapping("/{id}/regenerate")
    public ContentRequestResponseDto requestPartialRegen(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @Valid @RequestBody PartialRegenRequestDto request
    ) {
        return requestService.requestPartialRegen(actorId(jwt), id, request);
    }

    /** S06 특정 영상 버전의 단기(10분) HMAC 서명 MP4 다운로드 URL 및 권장 파일명을 발급합니다. */
    @GetMapping("/{id}/versions/{version}/download")
    public DownloadUrlResponseDto getDownloadUrl(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @PathVariable int version
    ) {
        return requestService.getDownloadUrl(actorId(jwt), id, version);
    }

    /** JWT {@code sub} 클레임에서 현재 로그인 사용자의 숫자 PK를 파싱합니다. */
    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
