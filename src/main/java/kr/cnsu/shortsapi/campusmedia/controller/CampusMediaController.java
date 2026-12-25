package kr.cnsu.shortsapi.campusmedia.controller;

import jakarta.validation.Valid;
import java.time.Duration;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaAdminPatchDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaAssetDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaListResponseDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaSyncRequestDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusMediaSyncResultDto;
import kr.cnsu.shortsapi.campusmedia.dto.CampusPhotoRecommendedResponseDto;
import kr.cnsu.shortsapi.campusmedia.dto.DepartmentDnaResponseDto;
import kr.cnsu.shortsapi.campusmedia.service.CampusMediaService;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 충남도립대학교 공식 사진함 API 컨트롤러 (v2.0).
 *
 * <ul>
 *   <li>{@code GET /api/v1/campus-photos}: 전체/학교 전체/14개 학과별 공식 사진 검색 및 집계</li>
 *   <li>{@code GET /api/v1/campus-photos/{id}/image|thumb}: 공개 이미지·썸네일 스트리밍</li>
 *   <li>{@code POST /api/v1/admin/campus-photos/sync}: 관리자 전용 {@code www.cnsu.ac.kr} 최신 동기화</li>
 *   <li>{@code PATCH /api/v1/admin/campus-photos/{id}}: 관리자 전용 추천·활성화·설명 큐레이션</li>
 * </ul>
 */
@RestController
@RequiredArgsConstructor
public class CampusMediaController {

    private final CampusMediaService campusMediaService;

    @GetMapping("/api/v1/campus-photos")
    public CampusMediaListResponseDto list(
            @RequestParam(required = false, defaultValue = "ALL") String scope,
            @RequestParam(required = false) String deptSlug,
            @RequestParam(required = false) String deptName,
            @RequestParam(required = false) String sceneTag,
            @RequestParam(required = false) Boolean recommendedOnly,
            @RequestParam(required = false) String q,
            @RequestParam(required = false, defaultValue = "false") boolean includeInactive,
            @RequestParam(required = false, defaultValue = "120") int limit,
            @RequestParam(required = false, defaultValue = "0") int offset,
            Authentication authentication
    ) {
        // v6.1: 오래된 JWT 클레임 대신 DB에서 최신 권한이 반영된 Security Authentication으로 ADMIN 여부 판정
        boolean isLiveAdmin = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        boolean allowInactive = includeInactive && isLiveAdmin;
        return campusMediaService.listAssets(
                scope, deptSlug, deptName, sceneTag, recommendedOnly, q, allowInactive, limit, offset);
    }

    /** S03 1클릭 "학과 공식 추천 화보 자동 담기" (v5.0). */
    @GetMapping("/api/v1/campus-photos/recommended")
    public CampusPhotoRecommendedResponseDto recommended(
            @RequestParam(required = false, defaultValue = "충남도립대학교") String deptName,
            @RequestParam(required = false, defaultValue = "4") int limit
    ) {
        return campusMediaService.recommendForDepartment(deptName, limit);
    }

    /** S03 14개 학과 스토리텔링 DNA(공감 훅·반전·공식 팩트·진로·실습복 아크) 조회 (v5.0). */
    @GetMapping("/api/v1/department-dna")
    public DepartmentDnaResponseDto departmentDna(
            @RequestParam(required = false, defaultValue = "충남도립대학교") String dept
    ) {
        return campusMediaService.getDepartmentDna(dept);
    }

    @GetMapping("/api/v1/campus-photos/{id}/image")
    public ResponseEntity<Resource> streamImage(@PathVariable String id) {
        return toImageResponse(campusMediaService.loadAssetFile(id, false));
    }

    @GetMapping("/api/v1/campus-photos/{id}/thumb")
    public ResponseEntity<Resource> streamThumb(@PathVariable String id) {
        return toImageResponse(campusMediaService.loadAssetFile(id, true));
    }

    @PostMapping("/api/v1/admin/campus-photos/sync")
    public CampusMediaSyncResultDto sync(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody(required = false) CampusMediaSyncRequestDto req
    ) {
        return campusMediaService.triggerAdminSync(Long.parseLong(jwt.getSubject()), req);
    }

    @PatchMapping("/api/v1/admin/campus-photos/{id}")
    public CampusMediaAssetDto patch(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String id,
            @Valid @RequestBody CampusMediaAdminPatchDto req
    ) {
        return campusMediaService.patchAsset(Long.parseLong(jwt.getSubject()), id, req);
    }

    private static ResponseEntity<Resource> toImageResponse(MediaStorageService.LoadedFile loaded) {
        return ResponseEntity.ok()
                .contentType(loaded.mediaType())
                .cacheControl(CacheControl.maxAge(Duration.ofHours(24)).cachePublic())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(loaded.fileName()).build().toString())
                .body(loaded.resource());
    }
}
