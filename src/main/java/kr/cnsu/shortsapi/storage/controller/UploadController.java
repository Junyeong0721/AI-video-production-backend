package kr.cnsu.shortsapi.storage.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.admin.dto.RolePermissionsDto;
import kr.cnsu.shortsapi.admin.service.AdminPolicyService;
import kr.cnsu.shortsapi.audit.service.AuditLogService;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.request.dto.PresignUploadRequestDto;
import kr.cnsu.shortsapi.request.dto.PresignUploadResponseDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import kr.cnsu.shortsapi.storage.service.MediaUrlSigner;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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

    private static final long MAX_RANGE_CHUNK_BYTES = 2L * 1024 * 1024;
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");

    private final MediaStorageService storageService;
    private final MediaUrlSigner mediaUrlSigner;
    private final UserRepository userRepository;
    private final AdminPolicyService policyService;
    private final AuditLogService auditLogService;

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
        if (!policyService.hasPermission(actor.getRole(), RolePermissionsDto.FEATURE_CREATE_REQUEST)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "현재 역할에는 영상 제작 파일 업로드 권한이 없습니다.");
        }
        if (!Boolean.TRUE.equals(request.portraitConsentConfirmed())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PORTRAIT_CONSENT_REQUIRED",
                    "초상권·저작권 사용 동의 확인 후 사진을 업로드할 수 있습니다.");
        }
        String baseOrigin = (configuredPublicOrigin != null && !configuredPublicOrigin.isBlank())
                ? configuredPublicOrigin.trim()
                : ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
        PresignUploadResponseDto raw = storageService.createPhotoPresign(actor.getId(), request, baseOrigin);
        auditLogService.record(actor.getId(), actor.getName(), "사진 업로드 동의 확인",
                request.fileName() + " (" + raw.fileKey() + ")");
        return new PresignUploadResponseDto(
                raw.uploadUrl(),
                mediaUrlSigner.signUrl(raw.publicUrl(), "photos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                raw.fileKey(),
                raw.headers()
        );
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
            @PathVariable String fileName,
            @RequestParam(required = false) Long exp,
            @RequestParam(required = false) String sig,
            @RequestHeader HttpHeaders requestHeaders,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) throws IOException {
        // 1) 허용되지 않은 카테고리(docs 등) · 확장자(.srt 등) · 내부 클린 마스터(*-raw.mp4)는 존재 은닉을 위해 404 즉시 차단 (QA11 P0-1)
        if (!"photos".equals(category) && !"videos".equals(category)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        String lowerName = fileName == null ? "" : fileName.toLowerCase(java.util.Locale.ROOT);
        if (fileName == null || fileName.contains("..")
                || !SAFE_FILENAME_PATTERN.matcher(fileName).matches()
                || MediaUrlSigner.isBlockedInternalFile(lowerName)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        boolean allowedExt = "photos".equals(category)
                ? (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") || lowerName.endsWith(".png") || lowerName.endsWith(".webp"))
                : (lowerName.endsWith(".mp4") || lowerName.endsWith(".webm") || lowerName.endsWith(".jpg") || lowerName.endsWith(".mp3"));
        if (!allowedExt) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        // 2) 디스크 조회 전 HMAC 만료 서명 검증 (미서명·위변조·만료 링크 403 차단 — v2.13)
        if (!mediaUrlSigner.verify(category, fileName, exp, sig)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "MEDIA_URL_INVALID_OR_EXPIRED",
                    "유효하지 않거나 만료된 미디어 접근 링크입니다. 페이지를 새로고침해 주세요.");
        }

        MediaStorageService.LoadedFile loaded = storageService.loadFile(category, fileName);
        ContentDisposition disposition = loaded.inline()
                ? ContentDisposition.inline().filename(loaded.fileName(), StandardCharsets.UTF_8).build()
                : ContentDisposition.attachment().filename(loaded.fileName(), StandardCharsets.UTF_8).build();

        long contentLength;
        long lastModified;
        try {
            contentLength = loaded.resource().contentLength();
            lastModified = loaded.resource().lastModified();
        } catch (java.io.FileNotFoundException | java.nio.file.NoSuchFileException e) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        CacheControl cacheControl = CacheControl.maxAge(10, TimeUnit.MINUTES).cachePrivate();

        // RFC 9110 §14.2 준수 + 다중 Range 헤더 우회 및 대량 파싱 DoS 차단 (v2.23/v2.24)
        List<String> rangeHeaders = requestHeaders.get(HttpHeaders.RANGE);
        boolean hasRange = false;
        boolean isMultiRange = false;
        String singleRangeHeader = null;
        if (rangeHeaders != null && !rangeHeaders.isEmpty()) {
            int totalRangeLen = 0;
            int nonBlankHeaders = 0;
            for (String h : rangeHeaders) {
                if (h == null || h.isBlank()) {
                    continue;
                }
                totalRangeLen += h.length();
                if (totalRangeLen > 128) {
                    return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                            .header(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength)
                            .build();
                }
                nonBlankHeaders++;
                if (h.contains(",") || nonBlankHeaders > 1) {
                    isMultiRange = true;
                } else {
                    singleRangeHeader = h;
                }
            }
            hasRange = nonBlankHeaders > 0;
        }

        List<HttpRange> ranges = null;
        if (hasRange && !isMultiRange && singleRangeHeader != null) {
            try {
                ranges = HttpRange.parseRanges(singleRangeHeader);
            } catch (IllegalArgumentException e) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength)
                        .build();
            }
        }

        if (ranges != null && !ranges.isEmpty()) {
            if (contentLength <= 0) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */0")
                        .build();
            }
            HttpRange range = ranges.get(0);
            long start = range.getRangeStart(contentLength);
            long end = range.getRangeEnd(contentLength);
            if (start < 0 || start >= contentLength || end < start) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength)
                        .build();
            }
            long rangeLength = Math.min(end - start + 1, MAX_RANGE_CHUNK_BYTES);
            long actualEnd = start + rangeLength - 1;
            Path targetPath = loaded.filePath() != null ? loaded.filePath() : loaded.resource().getFile().toPath();
            Resource partial = boundedRangeResource(targetPath, start, rangeLength);
            return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                    .contentType(loaded.mediaType())
                    .contentLength(rangeLength)
                    .cacheControl(cacheControl)
                    .lastModified(lastModified)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + actualEnd + "/" + contentLength)
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .header("X-Content-Type-Options", "nosniff")
                    .body(partial);
        }

        // 멀티 Range 요청(RFC 9110 §14.2): Spring의 Resource 자동 multipart/byteranges 변환 시 Content-Length 불일치를 방지하기 위해 직접 200 OK 스트리밍 (v2.23/v2.24)
        if (isMultiRange) {
            Path targetPath = loaded.filePath() != null ? loaded.filePath() : loaded.resource().getFile().toPath();
            servletResponse.setStatus(HttpStatus.OK.value());
            servletResponse.setContentType(loaded.mediaType().toString());
            servletResponse.setContentLengthLong(contentLength);
            servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, cacheControl.getHeaderValue());
            servletResponse.setDateHeader(HttpHeaders.LAST_MODIFIED, lastModified);
            servletResponse.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
            servletResponse.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());
            servletResponse.setHeader("X-Content-Type-Options", "nosniff");
            if (!"HEAD".equalsIgnoreCase(servletRequest.getMethod())) {
                Files.copy(targetPath, servletResponse.getOutputStream());
                servletResponse.flushBuffer();
            }
            return null;
        }

        return ResponseEntity.ok()
                .contentType(loaded.mediaType())
                .contentLength(contentLength)
                .cacheControl(cacheControl)
                .lastModified(lastModified)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(loaded.resource());
    }

    /**
     * 지연 오픈(Lazy Open) Range Resource (QA10 P2-1 / P3-4):
     * - HEAD 요청이나 응답 전송 전 연결 중단 시 getInputStream()이 호출되지 않으므로 SeekableByteChannel FD 누수 0건 보장.
     */
    private static Resource boundedRangeResource(Path path, long start, long length) {
        return new org.springframework.core.io.AbstractResource() {
            @Override
            public String getDescription() {
                return "BoundedRange[" + path.getFileName() + ":" + start + "+" + length + "]";
            }

            @Override
            public long contentLength() {
                return length;
            }

            @Override
            public InputStream getInputStream() throws IOException {
                SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ);
                try {
                    channel.position(start);
                } catch (IOException e) {
                    channel.close();
                    throw e;
                }
                InputStream raw = Channels.newInputStream(channel);
                return new InputStream() {
                    private long remaining = length;

                    @Override
                    public int read() throws IOException {
                        if (remaining <= 0) {
                            return -1;
                        }
                        int b = raw.read();
                        if (b >= 0) {
                            remaining--;
                        }
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        if (remaining <= 0) {
                            return -1;
                        }
                        int toRead = (int) Math.min(len, remaining);
                        int n = raw.read(b, off, toRead);
                        if (n > 0) {
                            remaining -= n;
                        }
                        return n;
                    }

                    @Override
                    public void close() throws IOException {
                        raw.close();
                    }
                };
            }
        };
    }
}
