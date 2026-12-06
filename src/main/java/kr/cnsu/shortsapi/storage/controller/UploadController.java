package kr.cnsu.shortsapi.storage.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.request.dto.PresignUploadRequestDto;
import kr.cnsu.shortsapi.request.dto.PresignUploadResponseDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * 사진 Presigned 업로드 및 저장 파일 서빙 API.
 * - POST /api/v1/uploads/presign: REQUESTER, ADMIN
 * - PUT  /api/v1/uploads/direct/{token}: 1회용 토큰 검증 업로드
 * - GET  /api/v1/files/{category}/{fileName}: 저장된 사진·영상·문서 안전 제공
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class UploadController {

    private final LocalFileStorageService storageService;
    private final UserRepository userRepository;

    @Value("${app.storage.public-origin:}")
    private String configuredPublicOrigin;

    @PostMapping("/uploads/presign")
    public PresignUploadResponseDto presign(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody PresignUploadRequestDto request
    ) {
        Long actorId = Long.valueOf(jwt.getSubject());
        User actor = userRepository.findById(actorId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "로그인이 필요합니다."));
        if (actor.getRole() == UserRole.REVIEWER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "검수자 계정은 파일을 업로드할 수 없습니다.");
        }
        String baseOrigin = (configuredPublicOrigin != null && !configuredPublicOrigin.isBlank())
                ? configuredPublicOrigin.trim()
                : ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
        return storageService.createPhotoPresign(request, baseOrigin);
    }

    @PutMapping("/uploads/direct/{token}")
    public ResponseEntity<Void> directUpload(
            @PathVariable String token,
            HttpServletRequest request
    ) throws IOException {
        storageService.receiveDirectUpload(token, request.getInputStream(), request.getContentType());
        return ResponseEntity.ok().build();
    }

    @GetMapping("/files/{category}/{fileName}")
    public ResponseEntity<Resource> serveFile(
            @PathVariable String category,
            @PathVariable String fileName
    ) {
        LocalFileStorageService.LoadedFile loaded = storageService.loadFile(category, fileName);
        ContentDisposition disposition = loaded.inline()
                ? ContentDisposition.inline().filename(loaded.fileName(), StandardCharsets.UTF_8).build()
                : ContentDisposition.attachment().filename(loaded.fileName(), StandardCharsets.UTF_8).build();

        return ResponseEntity.ok()
                .contentType(loaded.mediaType())
                .cacheControl(CacheControl.noCache())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(loaded.resource());
    }
}
