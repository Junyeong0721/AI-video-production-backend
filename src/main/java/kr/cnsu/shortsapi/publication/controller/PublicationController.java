package kr.cnsu.shortsapi.publication.controller;

import jakarta.validation.Valid;
import java.util.List;
import kr.cnsu.shortsapi.publication.dto.CreatePublicationRequestDto;
import kr.cnsu.shortsapi.publication.dto.PublicationResponseDto;
import kr.cnsu.shortsapi.publication.service.PublicationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * S07 배포 관리 REST 컨트롤러 — 프론트엔드 {@code src/lib/api/publications.ts}와 1:1 대응.
 *
 * <p>시스템 내 역할 및 권한 구조:
 * <ul>
 *   <li>조회({@code GET /api/v1/publications}): 관리자({@code ADMIN}) 및 동적 검수 권한({@code reviewVideo})을 보유한
 *       검수자({@code REVIEWER})에게 허용됩니다({@link PublicationService#list}에서 세부 검증).</li>
 *   <li>생성·취소·게시 내리기({@code POST}): {@link kr.cnsu.shortsapi.common.config.SecurityConfig}와
 *       {@link PublicationService} 양쪽에서 관리자({@code ADMIN}) 전용으로 보호됩니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/publications")
@RequiredArgsConstructor
public class PublicationController {

    private final PublicationService publicationService;

    /** 배포 이력 목록을 검색어({@code q}: 제목·학과) 및 페이지네이션 조건으로 최신순 조회합니다. */
    @GetMapping
    public List<PublicationResponseDto> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        return publicationService.list(actorId(jwt), q, page, size);
    }

    /** 검수 승인 완료({@code PUBLISH_PENDING}) 영상을 즉시 배포하거나 예약 배포로 등록합니다 (HTTP 201). */
    @PostMapping
    public ResponseEntity<PublicationResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreatePublicationRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(publicationService.create(actorId(jwt), request));
    }

    /** 예약 대기({@code SCHEDULED}) 상태의 배포를 취소하고 요청 상태를 {@code PUBLISH_PENDING}으로 되돌립니다. */
    @PostMapping("/{id}/cancel")
    public PublicationResponseDto cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return publicationService.cancel(actorId(jwt), id);
    }

    /** 이미 공개 중인({@code PUBLISHED}) 영상을 긴급 비공개 철회하고 기존 서명 미디어 URL을 즉시 무효화합니다. */
    @PostMapping("/{id}/unpublish")
    public PublicationResponseDto unpublish(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return publicationService.unpublish(actorId(jwt), id);
    }

    /** JWT {@code sub} 클레임에서 요청 수행 사용자 ID를 추출합니다. */
    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
