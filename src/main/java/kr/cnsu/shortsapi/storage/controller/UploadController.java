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
 * 미디어 파일 업로드(Presigned / Direct PUT) 및 보안 스트리밍 서빙 컨트롤러.
 *
 * <p><b>역할 및 아키텍처 흐름:</b>
 * <ul>
 *   <li><b>1단계 — 사전 서명 발급 ({@code POST /api/v1/uploads/presign}):</b>
 *       S03 제작 요청 화면에서 사진을 올리기 전 호출됩니다. 권한({@code FEATURE_CREATE_REQUEST})과
 *       초상권·저작권 동의 여부를 확인한 뒤 {@link MediaStorageService}에서 1회용 업로드 URL을 발급받고,
 *       감사 로그({@link AuditLogService})를 남긴 후 응답의 {@code publicUrl}에
 *       {@link MediaUrlSigner} 만료 서명을 부착해 반환합니다.</li>
 *   <li><b>2단계 — 1회용 직접 업로드 ({@code PUT /api/v1/uploads/direct/{token}}):</b>
 *       브라우저가 1단계에서 받은 일회성 토큰 경로로 바이너리를 전송합니다.
 *       실제 검증(토큰 만료·계정 정지/토큰 회수 여부·매직바이트·EXIF 메타데이터 제거)은
 *       {@link MediaStorageService#receiveDirectUpload}에 위임합니다.</li>
 *   <li><b>3단계 — 보안 미디어 서빙 ({@code GET /api/v1/files/{category}/{fileName}}):</b>
 *       포털(S02~S06) 및 공개 쇼츠 뷰어({@code /shorts/[id]})의 이미지·영상·오디오 요청을 처리합니다.
 *       허용 카테고리/확장자·내부 클린 마스터 차단 → HMAC 만료 서명 검증 → HTTP Range(206 Partial Content)
 *       지연 오픈 스트리밍 순으로 안전하게 응답합니다.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class UploadController {

    // ==========================================================================
    // 1. 상수 및 의존성 설정
    // ==========================================================================

    /**
     * 단일 HTTP Range 요청당 최대 응답 청크 크기 (2MB).
     * 모바일·브라우저가 {@code Range: bytes=0-}처럼 끝을 비워 요청할 때 수십 MB 영상을
     * 한 번에 쏴서 대역폭·메모리를 낭비하지 않도록 2MB 단위로 분할 스트리밍합니다.
     */
    private static final long MAX_RANGE_CHUNK_BYTES = 2L * 1024 * 1024;
    /** 경로 역참조({@code ../})나 특수문자를 원천 차단하기 위한 안전한 파일명 정규식 (영숫자·점·밑줄·하이픈, 최대 120자) */
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");

    private final MediaStorageService storageService;
    private final MediaUrlSigner mediaUrlSigner;
    private final UserRepository userRepository;
    private final AdminPolicyService policyService;
    private final AuditLogService auditLogService;

    /**
     * 리버스 프록시(Nginx/Cloudflare 등) 뒤에 배치되었을 때 클라이언트가 접근할 외부 오리진 URL.
     * 비어 있으면 현재 HTTP 요청의 컨텍스트 경로를 자동 추론합니다.
     */
    @Value("${app.storage.public-origin:}")
    private String configuredPublicOrigin;

    // ==========================================================================
    // 2. Presigned 사진 업로드 발급 및 1회용 바이너리 수신
    // ==========================================================================

    /**
     * 사진 업로드를 위한 1회용 Presigned 업로드 URL과 서명된 미리보기 URL을 발급합니다.
     *
     * <p>요청자 권한({@code FEATURE_CREATE_REQUEST})과 초상권·저작권 사용 동의({@code portraitConsentConfirmed})를
     * 필수 검증하며, 법적 분쟁 대비를 위해 동의 확인 이력을 감사 로그에 기록합니다.
     */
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
        // 초상권·저작권 미동의 상태에서의 사진 업로드를 서버 단에서 강제 차단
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
        // DB·스토리지에는 깔끔한 상대 경로를 유지하고, 프론트가 즉시 미리보기할 수 있도록 30분 만료 HMAC 서명을 부착해 반환
        return new PresignUploadResponseDto(
                raw.uploadUrl(),
                mediaUrlSigner.signUrl(raw.publicUrl(), "photos", MediaUrlSigner.PORTAL_TTL_SECONDS),
                raw.fileKey(),
                raw.headers()
        );
    }

    /**
     * {@link #presign}에서 발급한 1회용 토큰을 검증하고 사진 바이너리 스트림을 저장소에 직접 기록합니다.
     *
     * <p>S3/R2 Presigned PUT과 동일한 인터페이스를 제공하므로 JWT 인증 헤더 없이 호출되며,
     * 대신 일회성 토큰 검증과 발급 시점 대비 계정 회수 여부 재확인이 스토리지 서비스 내부에서 수행됩니다.
     */
    @PutMapping("/uploads/direct/{token}")
    public ResponseEntity<Void> directUpload(
            @PathVariable String token,
            HttpServletRequest request
    ) throws IOException {
        storageService.receiveDirectUpload(token, request.getInputStream(), request.getContentType());
        return ResponseEntity.ok().build();
    }

    // ==========================================================================
    // 3. HMAC 서명 검증 및 HTTP Range(206) 미디어 스트리밍 서빙
    // ==========================================================================

    /**
     * 저장된 사진·영상·음성 파일을 HMAC 서명 검증 및 HTTP Range(206 Partial Content) 지원과 함께 서빙합니다.
     *
     * <p><b>보안 및 스트리밍 설계 핵심:</b>
     * <ol>
     *   <li><b>존재 은닉(404 우선 차단):</b> 비공개 문서({@code docs/}), 자막({@code .srt}),
     *       무워터마크 클린 마스터({@code *-raw.mp4})는 서명 검증 전에 404로 즉시 거절해 파일 존재 여부를 노출하지 않습니다.</li>
     *   <li><b>디스크 I/O 이전 서명 검증(403):</b> {@link MediaUrlSigner#verify}로 만료 시간과 HMAC-SHA256 서명을
     *       검증하여 미서명·위변조·만료·게시 철회된 링크의 파일시스템 접근 자체를 막습니다.</li>
     *   <li><b>Range 헤더 DoS 방어 및 RFC 9110 §14.2 준수:</b>
     *       Range 헤더 총 길이가 128자를 넘으면 416으로 즉시 차단해 파싱 부하 공격을 방지합니다.
     *       단일 Range는 최대 2MB({@link #MAX_RANGE_CHUNK_BYTES}) 단위로 206 응답하고,
     *       멀티 Range({@code bytes=0-10, 20-30})는 Spring의 자동 {@code multipart/byteranges} 변환 시
     *       발생할 수 있는 Content-Length 불일치 버그를 피하기 위해 서블릿 응답으로 200 OK 전체 스트리밍합니다.</li>
     *   <li><b>보안 헤더:</b> {@code X-Content-Type-Options: nosniff}로 브라우저 MIME 스니핑(XSS)을 차단하고,
     *       {@code Cache-Control: private, max-age=600}으로 공용 프록시(CDN) 캐싱 유출을 막습니다.</li>
     * </ol>
     */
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
        // 3) 허용 확장자 화이트리스트 검사: 카테고리별로 브라우저 재생/표시에 필요한 미디어 확장자만 허용
        boolean allowedExt = "photos".equals(category)
                ? (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") || lowerName.endsWith(".png") || lowerName.endsWith(".webp"))
                : (lowerName.endsWith(".mp4") || lowerName.endsWith(".webm") || lowerName.endsWith(".jpg") || lowerName.endsWith(".mp3"));
        if (!allowedExt) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        // 4) 디스크 조회 전 HMAC 만료 서명 검증 (미서명·위변조·만료·게시 철회 링크 403 차단 — v2.13)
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
            // loadFile 통과 직후 고아 정리나 삭제로 파일이 사라진 TOCTOU 레이스도 500 대신 404로 정규화
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        // 서명된 비공개 미디어가 공용 CDN/프록시에 캐싱되어 제3자에게 노출되지 않도록 private 캐시만 허용
        CacheControl cacheControl = CacheControl.maxAge(10, TimeUnit.MINUTES).cachePrivate();

        // 5) Range 헤더 사전 분석: RFC 9110 §14.2 준수 + 다중 Range 헤더 우회 및 대량 파싱 DoS 차단 (v2.23/v2.24)
        //    - 중복 Range 헤더나 쉼표(,)가 포함된 다중 Range를 사전에 분류하고, 총 길이 128자 초과 시 즉시 416 거절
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

        // 6) 단일 Range 요청 처리: 206 Partial Content 응답 (최대 2MB 청크로 분할해 영상 탐색 시 즉각 반응)
        if (ranges != null && !ranges.isEmpty()) {
            if (contentLength <= 0) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */0")
                        .build();
            }
            HttpRange range = ranges.get(0);
            long start = range.getRangeStart(contentLength);
            long end = range.getRangeEnd(contentLength);
            // 시작 위치가 파일 크기를 넘거나 역전된 범위는 416 Range Not Satisfiable로 표준 응답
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

        // 7) 멀티 Range 요청 처리(RFC 9110 §14.2): Spring의 Resource 자동 multipart/byteranges 변환 시
        //    Content-Length 불일치를 방지하기 위해 서블릿 스트림으로 직접 200 OK 전체 응답 (v2.23/v2.24)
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
            // HEAD 요청은 헤더만 반환하고 본문 복사를 생략해 불필요한 디스크 I/O 방지
            if (!"HEAD".equalsIgnoreCase(servletRequest.getMethod())) {
                Files.copy(targetPath, servletResponse.getOutputStream());
                servletResponse.flushBuffer();
            }
            return null;
        }

        // 8) 일반 전체 파일 요청 처리 (200 OK + Accept-Ranges: bytes 선언으로 클라이언트에 구간 탐색 가능 알림)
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

    // ==========================================================================
    // 4. 지연 오픈(Lazy Open) 범위 스트리밍 리소스 헬퍼
    // ==========================================================================

    /**
     * 지연 오픈(Lazy Open) 방식의 제한 바이트 범위 {@link Resource}를 생성합니다 (QA10 P2-1 / P3-4).
     *
     * <p><b>왜 지연 오픈이 필요한가?</b>
     * 컨트롤러에서 미리 {@code InputStream}이나 {@code SeekableByteChannel}을 열어 {@code InputStreamResource}에 넘기면,
     * {@code HEAD} 요청이나 Spring이 본문을 쓰기 전에 클라이언트 소켓이 끊어질 때
     * {@code close()}가 호출되지 않아 파일 디스크립터(FD)가 영구 누수될 수 있습니다.
     * {@link #getInputStream()} 내부에서만 채널을 열고 {@code position(start)} 실패 시 즉시 닫으며,
     * 정확히 {@code length} 바이트까지만 읽도록 경계를 제한해 리소스 누수 0건을 보장합니다.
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
