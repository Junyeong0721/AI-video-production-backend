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
 * S07 배포 관리 API — 프론트엔드 src/lib/api/publications.ts와 1:1 대응.
 * 관리자(ADMIN) 전용입니다.
 */
@RestController
@RequestMapping("/api/v1/publications")
@RequiredArgsConstructor
public class PublicationController {

    private final PublicationService publicationService;

    @GetMapping
    public List<PublicationResponseDto> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        return publicationService.list(actorId(jwt), q, page, size);
    }

    @PostMapping
    public ResponseEntity<PublicationResponseDto> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreatePublicationRequestDto request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(publicationService.create(actorId(jwt), request));
    }

    @PostMapping("/{id}/cancel")
    public PublicationResponseDto cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return publicationService.cancel(actorId(jwt), id);
    }

    @PostMapping("/{id}/unpublish")
    public PublicationResponseDto unpublish(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id
    ) {
        return publicationService.unpublish(actorId(jwt), id);
    }

    private static Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
