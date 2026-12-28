package kr.cnsu.shortsapi.storage.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipError;
import kr.cnsu.shortsapi.auth.service.TokenRevocationService;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.request.dto.PresignUploadRequestDto;
import kr.cnsu.shortsapi.request.dto.PresignUploadResponseDto;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/**
 * 로컬 파일 저장소 및 Presigned 호환 업로드 어댑터 ({@link MediaStorageService} 기본 구현체).
 *
 * <p><b>전체 시스템에서의 역할:</b>
 * <ul>
 *   <li><b>사진 Presigned 업로드:</b> {@link kr.cnsu.shortsapi.storage.controller.UploadController}와 협력하여
 *       1회용 업로드 토큰 발급 → 스트림 수신 → 계정 회수 여부 재검증 → 매직바이트 검증 →
 *       {@link ImageMetadataStripper} 무손실 EXIF/GPS 제거 → {@code uploaded_media} 소유자 등록까지 수행합니다.</li>
 *   <li><b>입시 안내 문서 첨부 및 텍스트 추출:</b> PDF · DOCX · HWP · HWPX · TXT · MD 파일의 매직바이트,
 *       ZIP-Bomb, PDF 글리프 폭탄, XML ReDoS, MS949/UTF-16LE 인코딩을 방어·복원하여 본문과 핵심 팩트를 추출합니다.</li>
 *   <li><b>안전한 파일 서빙 및 고아 파일 회수:</b> 심볼릭 링크/경로 탈출({@code ../})을 차단해
 *       {@code photos/}·{@code videos/}만 공개 서빙하고, 24시간 이상 어떤 요청에도 연결되지 않은 고아 사진을
 *       {@code FOR UPDATE SKIP LOCKED} 기반으로 주기 회수합니다.</li>
 *   <li><b>클라우드 전환성:</b> 추후 S3/Cloudflare R2로 전환할 때 이 구현체만 교체하면
 *       컨트롤러·파이프라인·프론트엔드는 코드 수정 없이 그대로 동작합니다.</li>
 * </ul>
 */
@Service
public class LocalFileStorageService implements MediaStorageService {

    // ==========================================================================
    // 1. 용량·보안 한도 상수 및 Apache POI ZipBomb 방어 초기화
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(LocalFileStorageService.class);
    /** 사진 최대 업로드 용량 (10MB) */
    private static final long MAX_PHOTO_BYTES = 10L * 1024 * 1024;
    /** 첨부 문서 최대 업로드 용량 (15MB) */
    private static final long MAX_DOC_BYTES = 15L * 1024 * 1024;
    /** 1회용 Presigned 업로드 토큰 유효 기간 (10분) */
    private static final long PRESIGN_TTL_SECONDS = 600L;
    /** 서버 전체 동시 대기 가능한 Presigned 업로드 토큰 상한 (메모리 고갈 DoS 방지) */
    private static final int MAX_PENDING_UPLOADS = 500;
    /** 단일 사용자의 동시 대기 가능한 Presigned 업로드 토큰 상한 */
    private static final int MAX_PENDING_PER_USER = 30;
    /** 업로드 디렉터리 사용량 스캔 캐시 TTL (30초) */
    private static final long USAGE_CACHE_TTL_MS = 30_000L;
    /** 업로드 허용 최소 디스크 여유 공간 (200MB 미만이면 507 반환) */
    private static final long MIN_FREE_DISK_BYTES = 200L * 1024 * 1024;
    /** DOCX/HWPX 압축 해제 총 바이트 상한 (32MB) */
    private static final long MAX_DOCX_UNCOMPRESSED_BYTES = 32L * 1024 * 1024;
    /** DOCX/HWPX 단일 엔트리(이미지 등) 압축 해제 상한 (16MB) */
    private static final long MAX_DOCX_ENTRY_BYTES = 16L * 1024 * 1024;
    /** DOCX/HWPX 단일 XML/.rels 엔트리 상한 (4MB — DOM 파서 힙 팽창 방어) */
    private static final long MAX_DOCX_XML_ENTRY_BYTES = 4L * 1024 * 1024;
    /** DOCX/HWPX 전체 XML/.rels 합산 상한 (6MB) */
    private static final long MAX_DOCX_TOTAL_XML_BYTES = 6L * 1024 * 1024;
    /** DOCX/HWPX 압축 내부 최대 엔트리 개수 (200개) */
    private static final int MAX_DOCX_ENTRIES = 200;

    static {
        // Apache POI ZipBomb / OOM 방어 한도 (15MB 실제 대학 입시요강·이미지 포함 DOCX 허용 + ZipBomb 차단 — v2.28)
        ZipSecureFile.setMinInflateRatio(0.01d);
        ZipSecureFile.setMaxEntrySize(MAX_DOCX_ENTRY_BYTES);
        ZipSecureFile.setMaxTextSize(1_000_000L);
        ZipSecureFile.setMaxFileCount(MAX_DOCX_ENTRIES);
    }

    /** 허용되는 사진 MIME 타입과 저장 확장자 매핑 */
    private static final Map<String, String> PHOTO_MIME_TO_EXT = Map.of(
            "image/jpeg", ".jpg",
            "image/jpg", ".jpg",
            "image/png", ".png",
            "image/webp", ".webp"
    );
    /** 입시 안내 자료로 첨부 가능한 문서 확장자 화이트리스트 */
    private static final Set<String> ALLOWED_DOC_EXTS = Set.of(
            ".pdf", ".docx", ".hwp", ".hwpx", ".txt", ".md"
    );
    /** 공개 미디어 엔드포인트(/api/v1/files/**)는 사진·영상만 허용 (docs 및 .srt/.txt 비인증 노출 차단) */
    private static final Set<String> ALLOWED_PUBLIC_CATEGORIES = Set.of("photos", "videos");
    private static final Set<String> ALLOWED_PUBLIC_PHOTO_EXTS = Set.of(".jpg", ".jpeg", ".png", ".webp");
    /** videos/ 하위 공개 허용 확장자: UUID 기반 최종 MP4/WebM · 자동 추출 썸네일(.jpg) · TTS 미리듣기(.mp3/.wav). .srt/.wm.txt/docs는 차단 유지 */
    private static final Set<String> ALLOWED_PUBLIC_VIDEO_EXTS = Set.of(".mp4", ".webm", ".jpg", ".mp3", ".wav");
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");
    /** 문서 팩트 라인 추출 시 앞쪽 불릿/마크다운 기호(#, *, -, >, • 등)를 정리하는 정규식 */
    private static final Pattern LINE_BULLET_PREFIX = Pattern.compile("^[#*\\->•▪▫\\s]+");

    private final Path rootDir;
    private final JdbcTemplate jdbcTemplate;
    private final PlatformTransactionManager transactionManager;
    private final TokenRevocationService tokenRevocationService;
    /** 발급 후 아직 PUT 업로드가 완료되지 않은 1회용 Presigned 토큰 대기열 */
    private final Map<String, PendingUpload> pendingUploads = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong cachedUploadsBytes = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicLong cachedUploadsAtMs = new java.util.concurrent.atomic.AtomicLong(0L);

    // ==========================================================================
    // 2. 생성자 및 기본 메타 조회
    // ==========================================================================

    /** 단위 테스트 호환 1-인자 생성자 */
    public LocalFileStorageService(String localDir) {
        this(localDir, null, null, null);
    }

    /** 단위 테스트 호환 2-인자 생성자 */
    public LocalFileStorageService(String localDir, @Nullable JdbcTemplate jdbcTemplate) {
        this(localDir, jdbcTemplate, null, null);
    }

    /** 단위 테스트 호환 3-인자 생성자 */
    public LocalFileStorageService(
            String localDir,
            @Nullable JdbcTemplate jdbcTemplate,
            @Nullable PlatformTransactionManager transactionManager
    ) {
        this(localDir, jdbcTemplate, transactionManager, null);
    }

    @Autowired
    public LocalFileStorageService(
            @Value("${app.storage.local-dir:./uploads}") String localDir,
            @Nullable JdbcTemplate jdbcTemplate,
            @Nullable PlatformTransactionManager transactionManager,
            @Nullable TokenRevocationService tokenRevocationService
    ) {
        this.rootDir = Paths.get(localDir).toAbsolutePath().normalize();
        this.jdbcTemplate = jdbcTemplate;
        this.transactionManager = transactionManager;
        this.tokenRevocationService = tokenRevocationService;
    }

    @Override
    public String backendName() {
        return "local";
    }

    @Override
    public Path rootDirectory() {
        return rootDir;
    }

    // ==========================================================================
    // 3. 사진 Presigned 토큰 발급 및 1회용 직접 업로드 수신
    // ==========================================================================

    @Override
    public PresignUploadResponseDto createPhotoPresign(PresignUploadRequestDto req, String baseOrigin) {
        return createPhotoPresign(null, req, baseOrigin);
    }

    /**
     * 사진 업로드를 위한 1회용 Presigned 토큰을 발급하고 대기열에 등록합니다.
     *
     * <p>전체/사용자별 동시 대기 한도, 허용 이미지 MIME, 10MB 용량, 디스크 여유 공간을 사전 검사하며,
     * 추후 업로드 시점에 계정 정지·비밀번호 변경·강제 로그아웃 여부를 비교할 수 있도록
     * 단조 증가 시각({@code issuedAtMs})을 토큰 메타데이터에 함께 기록합니다.
     */
    @Override
    public PresignUploadResponseDto createPhotoPresign(Long actorId, PresignUploadRequestDto req, String baseOrigin) {
        purgeExpiredTokens();
        if (pendingUploads.size() >= MAX_PENDING_UPLOADS) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_UPLOADS",
                    "동시 업로드 대기 요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.");
        }
        if (actorId != null) {
            long userPending = pendingUploads.values().stream()
                    .filter(p -> actorId.equals(p.actorId()))
                    .count();
            if (userPending >= MAX_PENDING_PER_USER) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_UPLOADS",
                        "사용자별 동시 업로드 대기 한도를 초과했습니다. 잠시 후 다시 시도해 주세요.");
            }
        }
        String mime = req.contentType() == null ? "" : req.contentType().trim().toLowerCase(Locale.ROOT);
        String ext = PHOTO_MIME_TO_EXT.get(mime);
        if (ext == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_FILE_TYPE",
                    "JPG · PNG · WebP 이미지만 업로드할 수 있습니다.");
        }
        if (req.sizeBytes() <= 0 || req.sizeBytes() > MAX_PHOTO_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE",
                    "사진은 장당 10MB 이하만 업로드할 수 있습니다.");
        }
        ensureSufficientDiskSpace();

        String token = UUID.randomUUID().toString().replace("-", "");
        String storedName = UUID.randomUUID().toString().replace("-", "") + ext;
        String fileKey = "photos/" + storedName;

        // 동일 밀리초 내 토큰 발급과 비밀번호 변경/강제 로그아웃이 겹쳐도 순서가 명확하도록 단조 클록 사용
        long issuedAtMs = tokenRevocationService != null
                ? tokenRevocationService.nextMonotonicEpochMs()
                : System.currentTimeMillis();
        pendingUploads.put(token, new PendingUpload(
                actorId,
                fileKey,
                mime,
                MAX_PHOTO_BYTES,
                issuedAtMs,
                Instant.now().plusSeconds(PRESIGN_TTL_SECONDS)
        ));

        String normalizedOrigin = baseOrigin.replaceAll("/+$", "");
        String uploadUrl = normalizedOrigin + "/api/v1/uploads/direct/" + token;
        String publicUrl = "/api/v1/files/" + fileKey;

        return new PresignUploadResponseDto(
                uploadUrl,
                publicUrl,
                fileKey,
                Map.of("Content-Type", mime)
        );
    }

    /**
     * 1회용 토큰을 소비({@code remove})하고 업로드된 사진 바이너리를 검증·정화·원자 저장합니다.
     *
     * <p><b>다중 방어 계층:</b>
     * <ol>
     *   <li><b>1회용 소비 및 만료 검증:</b> {@code ConcurrentHashMap.remove}로 즉시 토큰을 회수해 재전송(Replay)을 차단합니다.</li>
     *   <li><b>발급 이후 계정 회수 재검증:</b> Presign 발급 후 10분 사이에 계정이 비활성화·잠금·비밀번호 변경·강제 로그아웃
     *       되었다면 업로드를 즉시 차단합니다(비밀번호 변경 시 JWT 1건 예외인 {@code token_exempt_digest}는 presign에 미적용).</li>
     *   <li><b>스트리밍 크기 제한 및 매직바이트 검증:</b> 임시 파일에 스트리밍하면서 10MB 초과 시 즉시 중단하고,
     *       선두 12바이트 매직넘버가 사전 서명된 이미지 형식과 일치하는지 확인합니다.</li>
     *   <li><b>무손실 메타데이터 제거:</b> {@link ImageMetadataStripper#strip}으로 EXIF GPS/기기/XMP를 제거하고
     *       구조가 깨진 파일은 실패(Fail-Closed) 처리합니다.</li>
     *   <li><b>원자적 이동 및 소유자 기록:</b> 임시 파일을 최종 경로로 이동한 뒤 {@code uploaded_media}에 소유자를 기록하며,
     *       DB 기록 실패 시 방금 쓴 물리 파일을 즉시 삭제해 고아 파일을 남기지 않습니다.</li>
     * </ol>
     */
    public void receiveDirectUpload(String token, InputStream body, String contentType) {
        if (token == null || token.isBlank() || token.length() > 64) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_UPLOAD_TOKEN",
                    "업로드 링크가 만료되었거나 유효하지 않습니다. 다시 시도해 주세요.");
        }
        PendingUpload pending = pendingUploads.remove(token);
        if (pending == null || Instant.now().isAfter(pending.expiresAt())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_UPLOAD_TOKEN",
                    "업로드 링크가 만료되었거나 유효하지 않습니다. 다시 시도해 주세요.");
        }
        // Presign 발급 후 비활성화/수동 잠금/비밀번호 초기화·변경/권한 변경된 계정이 사전 서명 토큰으로 업로드를 완료하지 못하도록 재검증 (v2.28/v2.30)
        // 주의: token_exempt_digest는 비밀번호 변경 시 해당 JWT 1개만 예외 허용하는 값이므로 presign 업로드 토큰에는 예외를 부여하지 않는다.
        if (jdbcTemplate != null && pending.actorId() != null) {
            Integer activeCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM users WHERE id = ? "
                            + "AND (status = 'ACTIVE' OR (status = 'LOCKED' AND locked_until IS NOT NULL AND locked_until <= NOW())) "
                            + "AND must_change_password = FALSE "
                            + "AND (tokens_revoked_before_ms IS NULL OR tokens_revoked_before_ms < ?)",
                    Integer.class, pending.actorId(), pending.issuedAtMs());
            if (activeCount == null || activeCount == 0) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "유효하지 않거나 비활성화된 계정의 업로드 요청입니다.");
            }
        }
        if (contentType != null && !contentType.isBlank()) {
            String suppliedMime = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (!"application/octet-stream".equals(suppliedMime)
                    && !suppliedMime.equals(pending.contentType())
                    && !("image/jpeg".equals(pending.contentType()) && "image/jpg".equals(suppliedMime))
                    && !("image/jpg".equals(pending.contentType()) && "image/jpeg".equals(suppliedMime))) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "CONTENT_TYPE_MISMATCH",
                        "사전 서명된 이미지 형식(" + pending.contentType() + ")과 업로드 Content-Type이 일치하지 않습니다.");
            }
        }

        ensureSufficientDiskSpace();
        Path target = resolveSafePath(pending.fileKey());
        Path tempFile = null;
        try {
            Files.createDirectories(target.getParent());
            tempFile = Files.createTempFile(target.getParent(), "upload-", ".tmp");
            byte[] header = new byte[12];
            int headerLen = 0;
            long totalRead = 0;
            byte[] buf = new byte[8192];
            try (var out = Files.newOutputStream(tempFile)) {
                int n;
                while ((n = body.read(buf)) != -1) {
                    totalRead += n;
                    if (totalRead > pending.maxBytes()) {
                        throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE",
                                "업로드 가능한 최대 파일 크기를 초과했습니다.");
                    }
                    if (headerLen < header.length) {
                        int copy = Math.min(n, header.length - headerLen);
                        System.arraycopy(buf, 0, header, headerLen, copy);
                        headerLen += copy;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (totalRead == 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "EMPTY_FILE",
                        "빈 파일(0바이트)은 업로드할 수 없습니다.");
            }
            byte[] magicSample = java.util.Arrays.copyOf(header, headerLen);
            if (!matchesImageMagic(magicSample, pending.contentType())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IMAGE_CONTENT",
                        "유효한 JPG · PNG · WebP 이미지 파일이 아닙니다.");
            }
            // 업로드 이미지에서 EXIF GPS · 촬영기기 · XMP · 주석 메타데이터를 무손실 제거 (v2.13 · QA13 fail-closed)
            byte[] rawBytes = Files.readAllBytes(tempFile);
            byte[] sanitized;
            try {
                sanitized = ImageMetadataStripper.strip(rawBytes, pending.contentType());
            } catch (IllegalArgumentException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IMAGE_CONTENT",
                        "손상되었거나 비정상적인 이미지 파일 구조입니다.");
            }
            if (sanitized != rawBytes && sanitized.length > 0) {
                Files.write(tempFile, sanitized);
            }
            Files.move(tempFile, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tempFile = null;
            cachedUploadsAtMs.set(0L);
            // 교차 사용자 storage_key 하이재킹·무단 삭제 방지를 위해 업로드 소유자 기록 (QA13 P0-1 · v2.22 DB 실패 시 고아 파일 회수)
            if (jdbcTemplate != null && pending.actorId() != null) {
                try {
                    jdbcTemplate.update(
                            "INSERT INTO uploaded_media (storage_key, owner_id) VALUES (?, ?) "
                                    + "ON CONFLICT (storage_key) DO NOTHING",
                            pending.fileKey(), pending.actorId());
                } catch (RuntimeException e) {
                    deleteQuietly(pending.fileKey());
                    throw e;
                }
            }
        } catch (ApiException e) {
            throw e;
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_WRITE_FAILED",
                    "파일 저장에 실패했습니다.");
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ==========================================================================
    // 4. 입시 안내 문서 검증·저장 및 본문/팩트 추출
    // ==========================================================================

    /**
     * 입시 안내 문서(PDF · DOCX · HWP · HWPX · TXT · MD)를 안전하게 저장하고 AI용 본문/핵심 팩트를 추출합니다.
     *
     * <p><b>처리 흐름 및 보안 가드:</b>
     * <ol>
     *   <li>빈 파일(0B)·15MB 초과·비허용 확장자 차단 및 표시 파일명 제어문자/Bidi 방향 문자 정화</li>
     *   <li>확장자별 매직바이트 일치 여부 확인 ({@link #matchesDocumentMagic})</li>
     *   <li>DOCX/HWPX는 디스크에 쓰기 전 {@link #isDocxArchiveWithinLimits}로 실제 압축 해제 용량을 실측해 ZIP-Bomb 사전 차단</li>
     *   <li>비공개 {@code docs/} 디렉터리에 UUID 파일명으로 저장 (외부 {@code /api/v1/files/docs/...} 접근은 원천 차단됨)</li>
     *   <li>추출 텍스트에서 PostgreSQL {@code TEXT/JSONB}가 거부하는 NUL({@code \u0000}) 제거 후 8,000자로 절단하고,
     *       최대 5개의 핵심 팩트 문장을 추려 반환합니다. 파싱 중 예외 발생 시 저장한 파일을 즉시 삭제합니다.</li>
     * </ol>
     */
    public StoredDocument storeDocument(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EMPTY_FILE",
                    "빈 파일(0바이트)은 첨부할 수 없습니다.");
        }
        if (file.getSize() > MAX_DOC_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE",
                    "문서는 파일당 15MB 이하만 첨부할 수 있습니다.");
        }

        String originalName = sanitizeDisplayName(file.getOriginalFilename(), "document.txt");
        String ext = extractExt(originalName);
        if (!ALLOWED_DOC_EXTS.contains(ext)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_FILE_TYPE",
                    "PDF · DOCX · HWP · HWPX · TXT · MD 파일만 첨부할 수 있습니다.");
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UPLOAD_READ_FAILED",
                    "문서 파일을 읽는 중 오류가 발생했습니다.");
        }
        if (!matchesDocumentMagic(bytes, ext)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DOCUMENT_CONTENT",
                    "파일 확장자와 실제 내용이 일치하지 않는 문서입니다. 정상적인 PDF·DOCX·HWP·TXT 파일을 올려 주세요.");
        }
        ensureSufficientDiskSpace();
        // DOCX/HWPX ZIP-Bomb 사전 차단: 디스크 기록 전 실제 스트림 압축 해제 크기를 검증 (v2.22/v2.24/v2.28 fail-closed)
        if (".docx".equals(ext) || ".hwpx".equals(ext)) {
            try {
                if (!isDocxArchiveWithinLimits(bytes)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DOCUMENT_CONTENT",
                            "비정상적으로 크거나 손상된 문서 파일입니다. 정상적인 문서 파일을 올려 주세요.");
                }
            } catch (IOException | IllegalArgumentException | java.util.zip.ZipError e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DOCUMENT_CONTENT",
                        "손상되었거나 열 수 없는 압축 문서 파일입니다.");
            }
        }

        String storedName = UUID.randomUUID().toString().replace("-", "") + ext;
        String storageKey = "docs/" + storedName;
        Path target = resolveSafePath(storageKey);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
            cachedUploadsAtMs.set(0L);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_WRITE_FAILED",
                    "문서 저장에 실패했습니다.");
        }

        try {
            String rawText = ".hwpx".equals(ext)
                    ? extractHwpxTextSafe(target)
                    : extractDocumentText(bytes, ext);
            String extractedText = null;
            List<String> facts = new ArrayList<>();
            if (rawText != null) {
                // PostgreSQL TEXT/JSONB는 NUL 바이트(\u0000)를 허용하지 않으므로 저장 전 일괄 제거
                rawText = rawText.replace("\u0000", "");
            }
            if (rawText != null && !rawText.isBlank()) {
                extractedText = rawText.length() > 8000 ? rawText.substring(0, 8000) : rawText;
                // 15MB 전체가 아닌 8,000자 제한 extractedText에서만 팩트 라인을 추출해 CPU/힙 DoS 차단
                for (String line : extractedText.split("\\R")) {
                    String cleaned = LINE_BULLET_PREFIX.matcher(line).replaceFirst("").trim();
                    if (cleaned.length() >= 4 && cleaned.length() <= 80 && !facts.contains(cleaned)) {
                        facts.add(cleaned);
                        if (facts.size() >= 5) {
                            break;
                        }
                    }
                }
            }
            if (facts.isEmpty()) {
                String baseTitle = originalName.substring(0, Math.max(1, originalName.length() - ext.length()));
                facts.add("첨부 문서: " + baseTitle);
                facts.add("충남도립대학교 입시 안내 자료 (" + formatSizeLabel(bytes.length) + ")");
            }

            return new StoredDocument(
                    "doc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    originalName,
                    formatSizeLabel(bytes.length),
                    storageKey,
                    extractedText,
                    facts
            );
        } catch (Throwable t) {
            deleteQuietly(storageKey);
            throw t;
        }
    }

    // ==========================================================================
    // 5. 공개 미디어 로드 · 내부 파이프라인 바이트 저장 · 사용량 조회
    // ==========================================================================

    /**
     * 공개 허용된 미디어({@code photos/}, {@code videos/}) 파일을 심볼릭 링크·경로 탈출 방어 후 로드합니다.
     *
     * <p>{@code UploadController}가 1차 차단한 뒤에도 서비스 계층에서 카테고리·확장자·내부 클린 마스터
     * ({@code *-raw.mp4})·심볼릭 링크·{@code toRealPath()} 루트 경계를 한 번 더 확인하는 심층 방어(Defense-in-Depth)를 적용합니다.
     */
    public LoadedFile loadFile(String category, String fileName) {
        if (category == null || !ALLOWED_PUBLIC_CATEGORIES.contains(category)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        if (fileName == null || !SAFE_FILENAME_PATTERN.matcher(fileName).matches()
                || fileName.contains("..") || MediaUrlSigner.isBlockedInternalFile(fileName)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }

        String ext = extractExt(fileName);
        if ("photos".equals(category) && !ALLOWED_PUBLIC_PHOTO_EXTS.contains(ext)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        if ("videos".equals(category) && !ALLOWED_PUBLIC_VIDEO_EXTS.contains(ext)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }

        Path target = resolveSafePath(category + "/" + fileName);
        if (!Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }
        try {
            Path realRoot = rootDir.toRealPath();
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
            }
        } catch (IOException e) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "파일을 찾을 수 없습니다.");
        }

        MediaType mediaType = switch (ext) {
            case ".jpg", ".jpeg" -> MediaType.IMAGE_JPEG;
            case ".png" -> MediaType.IMAGE_PNG;
            case ".webp" -> MediaType.parseMediaType("image/webp");
            case ".mp4" -> MediaType.parseMediaType("video/mp4");
            case ".webm" -> MediaType.parseMediaType("video/webm");
            case ".mp3" -> MediaType.parseMediaType("audio/mpeg");
            case ".wav" -> MediaType.parseMediaType("audio/wav");
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
        return new LoadedFile(new FileSystemResource(target), target, mediaType, fileName, true);
    }

    /**
     * 내부 AI 파이프라인(영상 클립·TTS·썸네일 등)이 생성한 바이너리를 임시 파일 경유로 원자적 저장합니다.
     * 쓰기 도중 장애가 나더라도 반쪽짜리 파일이 노출되지 않도록 {@code createTempFile → move(REPLACE_EXISTING)} 패턴을 사용합니다.
     */
    @Override
    public Path storeBytes(String storageKey, byte[] data) {
        if (data == null || data.length == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EMPTY_FILE", "빈 파일은 저장할 수 없습니다.");
        }
        Path target = resolveSafePath(storageKey);
        Path tmp = null;
        try {
            Files.createDirectories(target.getParent());
            tmp = Files.createTempFile(target.getParent(), "media-", ".tmp");
            Files.write(tmp, data);
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmp = null;
            cachedUploadsAtMs.set(0L);
            return target;
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_WRITE_FAILED",
                    "미디어 파일 저장에 실패했습니다.");
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public boolean exists(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return false;
        }
        try {
            Path target = resolveSafePath(storageKey);
            return Files.exists(target) && Files.isRegularFile(target);
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public long sizeBytes(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return 0L;
        }
        try {
            Path target = resolveSafePath(storageKey);
            return Files.isRegularFile(target) ? Files.size(target) : 0L;
        } catch (Exception ignored) {
            return 0L;
        }
    }

    /**
     * 스토리지 파티션 용량과 업로드 디렉터리 누적 사용량을 반환합니다.
     * 관리자 화면 폴링 등으로 {@code Files.walk}가 과도하게 반복되지 않도록 30초 TTL 캐시를 적용합니다.
     */
    @Override
    public StorageUsageSnapshot inspectUsage() {
        long total = 0L;
        long usable = 0L;
        long uploads = cachedUploadsBytes.get();
        try {
            Files.createDirectories(rootDir);
            var store = Files.getFileStore(rootDir);
            total = store.getTotalSpace();
            usable = store.getUsableSpace();
            long now = System.currentTimeMillis();
            if (now - cachedUploadsAtMs.get() >= USAGE_CACHE_TTL_MS) {
                // 최대 깊이 3 + 심볼릭 링크 미추적으로 대량 호출 DoS 및 외부 루프 차단 (QA10 P2-4)
                try (var walk = Files.walk(rootDir, 3)) {
                    uploads = walk
                            .filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                            .mapToLong(p -> {
                                try {
                                    return Files.size(p);
                                } catch (IOException ignored) {
                                    return 0L;
                                }
                            })
                            .sum();
                }
                cachedUploadsBytes.set(uploads);
                cachedUploadsAtMs.set(now);
            }
        } catch (Exception ignored) {
            // 파일시스템 조회 실패 시 0으로 폴백
        }
        return new StorageUsageSnapshot(backendName(), rootDir.toString(), total, usable, uploads);
    }

    @Override
    public void deleteQuietly(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        try {
            Path target = resolveSafePath(storageKey);
            if (!Files.isSymbolicLink(target) && Files.deleteIfExists(target)) {
                cachedUploadsAtMs.set(0L);
            }
        } catch (Exception ignored) {
            // 파일 정리 실패는 트랜잭션 롤백 사유로 삼지 않음
        }
    }

    /**
     * 사진 URL 또는 상대 storage_key로부터 DB 저장용 (storage_key, mime_type, size_bytes) 메타데이터를 추출합니다.
     * - 형준님 V1__init.sql(request_assets: storage_key / mime_type / size_bytes / nullable image_url) 정합화용.
     */
    public StoredFileMeta resolvePhotoMetadata(String imageUrlOrKey) {
        if (imageUrlOrKey == null || imageUrlOrKey.isBlank()) {
            return new StoredFileMeta(null, null, null);
        }
        String trimmed = imageUrlOrKey.trim();
        String pathOnly = trimmed.split("[?#]", 2)[0];
        String storageKey = null;
        // 외부 도메인 URL의 경로 오매칭 방지: 상대 /api/v1/files/ 또는 photos/ 경로만 로컬 키로 해석
        if (pathOnly.startsWith("/api/v1/files/")) {
            String candidate = pathOnly.substring("/api/v1/files/".length()).replaceFirst("^/+", "");
            storageKey = normalizeSafePhotoKey(candidate);
        } else if (pathOnly.startsWith("photos/")) {
            storageKey = normalizeSafePhotoKey(pathOnly);
        }

        String pathForExt = storageKey != null ? storageKey : pathOnly;
        String ext = extractExt(pathForExt);
        String mimeType = switch (ext) {
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".png" -> "image/png";
            case ".webp" -> "image/webp";
            default -> null;
        };

        Long sizeBytes = null;
        if (storageKey != null) {
            try {
                Path target = resolveSafePath(storageKey);
                if (Files.exists(target) && Files.isRegularFile(target)) {
                    sizeBytes = Files.size(target);
                }
            } catch (Exception ignored) {
                // 로컬에 아직 없는 외부/샘플 키는 sizeBytes null 유지
            }
        }
        return new StoredFileMeta(storageKey, mimeType, sizeBytes);
    }

    private static String normalizeSafePhotoKey(String candidate) {
        if (candidate == null || !candidate.startsWith("photos/") || candidate.contains("..")) {
            return null;
        }
        String fileName = candidate.substring("photos/".length());
        if (!SAFE_FILENAME_PATTERN.matcher(fileName).matches()) {
            return null;
        }
        String ext = extractExt(fileName);
        return ALLOWED_PUBLIC_PHOTO_EXTS.contains(ext) ? "photos/" + fileName : null;
    }

    /** 내부 파이프라인(SRT·FFmpeg 합성기 등)이 안전하게 관리 디렉터리 내 경로를 해석할 때 사용합니다. */
    public Path resolveManagedPath(String storageKey) {
        return resolveSafePath(storageKey);
    }

    /**
     * 내장 공식 캠퍼스 사진(/samples/campus/*.jpg)의 실제 이미지 바이트를 클래스패스에서 안전하게 읽어옵니다 (v2.16).
     * - 경로 탈출(../) 및 비허용 파일명은 원천 차단하고 null을 반환합니다.
     */
    @Override
    public byte[] readBuiltInSampleBytes(String sampleUrl) {
        if (sampleUrl == null || sampleUrl.isBlank()) {
            return null;
        }
        String clean = sampleUrl.trim().split("[?#]", 2)[0];
        if (!clean.startsWith("/samples/campus/") || clean.contains("..")) {
            return null;
        }
        String fileName = clean.substring("/samples/campus/".length());
        if (!SAFE_FILENAME_PATTERN.matcher(fileName).matches()) {
            return null;
        }
        String ext = extractExt(fileName);
        if (!ALLOWED_PUBLIC_PHOTO_EXTS.contains(ext)) {
            return null;
        }
        org.springframework.core.io.ClassPathResource res =
                new org.springframework.core.io.ClassPathResource("samples/campus/" + fileName);
        if (!res.exists()) {
            return null;
        }
        try (InputStream in = res.getInputStream()) {
            byte[] bytes = in.readAllBytes();
            return bytes.length > 0 ? bytes : null;
        } catch (IOException e) {
            return null;
        }
    }

    // ==========================================================================
    // 6. 문서 텍스트 추출기 (PDF · DOCX · HWPX · TXT/MD) 및 DoS/ReDoS/인코딩 가드
    // ==========================================================================

    /**
     * 문서 확장자별 본문 텍스트를 추출합니다.
     *
     * <p><b>포맷별 보안/호환 가드:</b>
     * <ul>
     *   <li><b>TXT/MD:</b> {@link #decodeTextDocument}로 UTF-16LE/BE BOM, UTF-8, 한국어 레거시 MS949/CP949를 자동 복원합니다.</li>
     *   <li><b>PDF:</b> PDFBox 임시파일 스트림 캐시({@code createTempFileOnlyStreamCache})로 대용량 스트림 힙 점유를 막고,
     *       최대 20페이지·글리프 단위 16,384자에서 센티넬 예외로 즉시 중단해 단일 페이지 Flate/글리프 폭탄 OOM을 차단합니다.</li>
     *   <li><b>DOCX:</b> {@code static} 블록에서 설정한 {@link ZipSecureFile} 한도와 사전 {@link #isDocxArchiveWithinLimits}
     *       검증 이후 Apache POI {@link XWPFWordExtractor}로 본문을 추출합니다.</li>
     *   <li><b>HWPX:</b> {@code ZipFile} 중앙 디렉터리 기반 안전 추출({@link #extractHwpxText})을 사용합니다.
     *       (구형 바이너리 {@code .hwp}는 OLE2 시그니처만 검증하고 텍스트 추출 대신 문서명 기반 기본 팩트로 폴백합니다.)</li>
     * </ul>
     */
    private String extractDocumentText(byte[] bytes, String ext) {
        try {
            if (".txt".equals(ext) || ".md".equals(ext)) {
                return decodeTextDocument(bytes);
            }
            if (".pdf".equals(ext)) {
                try (PDDocument pdf = Loader.loadPDF(
                        new RandomAccessReadBuffer(bytes), "", null, null, IOUtils.createTempFileOnlyStreamCache())) {
                    // 단일 페이지 Flate/글리프 폭탄 PDF의 processPage() 힙 OOM 차단: 글리프 단위로 16,384자 즉시 중단 (v2.30)
                    final int maxPdfChars = 16_384;
                    StringBuilder pdfBuf = new StringBuilder(4096);
                    StringBuilder earlyBuf = new StringBuilder(4096);
                    RuntimeException stopSentinel = new RuntimeException("PDF_CHAR_LIMIT");
                    PDFTextStripper stripper = new PDFTextStripper() {
                        private int seenChars = 0;

                        @Override
                        protected void processTextPosition(TextPosition text) {
                            String u = text == null ? null : text.getUnicode();
                            if (u != null && !u.isEmpty()) {
                                int rem = maxPdfChars - earlyBuf.length();
                                if (rem > 0) {
                                    earlyBuf.append(u, 0, Math.min(u.length(), rem));
                                }
                                seenChars += u.length();
                                if (seenChars > maxPdfChars) {
                                    throw stopSentinel;
                                }
                            }
                            super.processTextPosition(text);
                        }
                    };
                    stripper.setEndPage(Math.min(pdf.getNumberOfPages(), 20));
                    java.io.Writer boundedWriter = new java.io.Writer() {
                        @Override
                        public void write(char[] cbuf, int off, int len) {
                            int remaining = maxPdfChars - pdfBuf.length();
                            if (remaining <= 0) {
                                throw stopSentinel;
                            }
                            int take = Math.min(len, remaining);
                            pdfBuf.append(cbuf, off, take);
                            if (pdfBuf.length() >= maxPdfChars) {
                                throw stopSentinel;
                            }
                        }
                        @Override public void flush() {}
                        @Override public void close() {}
                    };
                    try {
                        stripper.writeText(pdf, boundedWriter);
                    } catch (RuntimeException ex) {
                        if (ex != stopSentinel) {
                            throw ex;
                        }
                    }
                    return !pdfBuf.isEmpty() ? pdfBuf.toString() : earlyBuf.toString();
                }
            }
            if (".docx".equals(ext)) {
                try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes));
                     XWPFWordExtractor extractor = new XWPFWordExtractor(doc)) {
                    return extractor.getText();
                }
            }
            if (".hwpx".equals(ext)) {
                return extractHwpxText(bytes);
            }
        } catch (Exception | ZipError e) {
            log.warn("Document text extraction fallback for ext={}: {}", ext, e.getMessage());
        }
        return null;
    }

    /**
     * UTF-8을 우선 시도하고, 한글 윈도우 환경에서 생성된 ZIP(CP949/MS949 파일명)의 경우 MS949로 폴백해 엽니다.
     */
    private static java.util.zip.ZipFile openZipWithFallback(java.io.File file) throws IOException {
        try {
            return new java.util.zip.ZipFile(file, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException | java.util.zip.ZipException utf8Err) {
            // JDK 17/21+ ZipFile은 잘못된 UTF-8 CEN 엔트리명을 ZipException으로 감싸 던지므로 함께 포착해 MS949 폴백 (v2.28)
            return new java.util.zip.ZipFile(file, java.nio.charset.Charset.forName("MS949"));
        }
    }

    /** 이미 디스크에 저장된 HWPX 파일에서 안전하게 텍스트를 추출하며, 실패 시 null 폴백(문서 업로드는 유지)합니다. */
    private static String extractHwpxTextSafe(Path savedHwpx) {
        try {
            return extractHwpxTextFromFile(savedHwpx);
        } catch (Exception | ZipError e) {
            log.warn("Document text extraction fallback for ext=.hwpx: {}", e.getMessage());
            return null;
        }
    }

    /**
     * HWPX(OWPML ZIP) 내 {@code Contents/section*.xml} 본문 텍스트를 {@code ZipFile} 중앙 디렉터리 기반으로 안전 추출합니다 (QA11 P2-2).
     *
     * <p><b>왜 {@code ZipInputStream} 대신 {@code ZipFile}을 사용하는가?</b>
     * {@code ZipInputStream}은 건너뛰는 엔트리(이미지·임베드 파일 등)도 {@code closeEntry()} 시점에 전부 압축 해제하며 스킵하므로
     * Zip-Bomb이 포함된 HWPX에서 심각한 CPU DoS가 발생합니다. {@code ZipFile}은 중앙 디렉터리에서
     * {@code contents/section*.xml}만 골라 랜덤 액세스하므로 비본문 엔트리의 압축을 아예 풀지 않습니다.
     */
    private static String extractHwpxText(byte[] bytes) throws IOException {
        Path tmpZip = Files.createTempFile("cnsu-hwpx-", ".zip");
        try {
            Files.write(tmpZip, bytes);
            return extractHwpxTextFromFile(tmpZip);
        } finally {
            Files.deleteIfExists(tmpZip);
        }
    }

    /**
     * HWPX ZIP 파일에서 최대 200개 엔트리·30개 섹션·누적 2MB·16,000자 한도 내에서 본문 XML을 추출합니다.
     */
    private static String extractHwpxTextFromFile(Path zipPath) throws IOException {
        final int maxEntries = 200;
        final int maxSectionEntries = 30;
        final int maxTotalBytes = 2 * 1024 * 1024;
        final int maxChars = 16_000;
        StringBuilder sb = new StringBuilder();
        int scanned = 0;
        int extractedSections = 0;
        int totalRead = 0;
        byte[] buf = new byte[4096];
        try (java.util.zip.ZipFile zipFile = openZipWithFallback(zipPath.toFile())) {
            java.util.Enumeration<? extends ZipEntry> en = zipFile.entries();
            while (en.hasMoreElements() && scanned < maxEntries && extractedSections < maxSectionEntries && sb.length() < maxChars) {
                ZipEntry entry = en.nextElement();
                scanned++;
                String name = entry.getName();
                if (entry.isDirectory() || name == null
                        || !name.toLowerCase(Locale.ROOT).matches("^contents/section\\d+\\.xml$")) {
                    continue;
                }
                long declaredSize = entry.getSize();
                if (declaredSize < 0) {
                    continue;
                }
                extractedSections++;
                java.io.ByteArrayOutputStream sectionOut = new java.io.ByteArrayOutputStream();
                try (InputStream is = zipFile.getInputStream(entry)) {
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        totalRead += n;
                        if (totalRead > maxTotalBytes) {
                            break;
                        }
                        sectionOut.write(buf, 0, n);
                    }
                }
                String xml = sectionOut.toString(StandardCharsets.UTF_8);
                String text = stripHwpxXmlTagsLinear(xml, maxChars - sb.length());
                if (!text.isBlank()) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
                if (totalRead > maxTotalBytes) {
                    break;
                }
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /**
     * 선형 O(N) HWPX XML 태그 제거기 (v2.24):
     * - `<[^>]+>` 정규식의 2차 ReDoS('<' 반복 시 O(N^2) 백트래킹)를 원천 차단합니다.
     * - `&amp;`는 `&lt;`/`&gt;` 등 다른 엔티티 복원 이후 마지막에 해제해 이중 언이스케이프를 방지합니다.
     */
    public static String stripHwpxXmlTagsLinear(String xml, int maxChars) {
        if (xml == null || xml.isEmpty() || maxChars <= 0) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(xml.length(), maxChars));
        boolean inTag = false;
        boolean lastWasSpace = false;
        int len = xml.length();
        for (int i = 0; i < len && out.length() < maxChars; i++) {
            char ch = xml.charAt(i);
            if (ch == '<') {
                // 문단 종료 태그(</p>, </hp:p>)는 줄바꿈으로 보존
                if (xml.regionMatches(true, i, "</p>", 0, 4)
                        || xml.regionMatches(true, i, "</hp:p>", 0, 7)) {
                    out.append('\n');
                    lastWasSpace = true;
                } else if (!lastWasSpace && !out.isEmpty()) {
                    out.append(' ');
                    lastWasSpace = true;
                }
                inTag = true;
                continue;
            }
            if (inTag) {
                if (ch == '>') {
                    inTag = false;
                }
                continue;
            }
            if (ch == ' ' || ch == '\t') {
                if (!lastWasSpace) {
                    out.append(' ');
                    lastWasSpace = true;
                }
            } else {
                out.append(ch);
                lastWasSpace = (ch == '\n' || ch == '\r');
            }
        }
        return out.toString()
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    // ==========================================================================
    // 7. 고아 업로드 파일 주기 회수 (MVCC 경합 방지)
    // ==========================================================================

    /**
     * 24시간 이상 어떤 요청에도 연결되지 않은 고아 업로드 사진을 매시간 주기적으로 회수합니다 (QA13 P2-7).
     * 사용자가 S03 작성 화면에서 사진을 먼저 업로드한 뒤 요청을 저장하지 않고 이탈한 경우를 정리합니다.
     */
    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 120_000L)
    public void scheduledCleanupOrphanUploads() {
        cleanupOrphanUploads(java.time.Duration.ofHours(24));
    }

    /**
     * {@code minAge} 이전에 업로드되었고 3개 참조 테이블({@code request_assets}, {@code content_requests},
     * {@code proposal_scenes}) 어디에서도 쓰이지 않는 최대 200건의 고아 미디어를 건별 트랜잭션으로 정리합니다.
     */
    public int cleanupOrphanUploads(java.time.Duration minAge) {
        if (jdbcTemplate == null || minAge == null) {
            return 0;
        }
        try {
            java.sql.Timestamp cutoff = java.sql.Timestamp.from(Instant.now().minus(minAge));
            List<String> orphanKeys = jdbcTemplate.queryForList(
                    "SELECT um.storage_key FROM uploaded_media um "
                            + "WHERE um.created_at < ? "
                            + "AND NOT EXISTS (SELECT 1 FROM request_assets ra WHERE ra.storage_key = um.storage_key) "
                            + "AND NOT EXISTS (SELECT 1 FROM content_requests r WHERE r.thumb_image_url = '/api/v1/files/' || um.storage_key) "
                            + "AND NOT EXISTS (SELECT 1 FROM proposal_scenes ps WHERE ps.image_url = '/api/v1/files/' || um.storage_key) "
                            + "ORDER BY um.storage_key ASC LIMIT 200",
                    String.class, cutoff);
            int cleaned = 0;
            TransactionTemplate txTemplate = transactionManager != null
                    ? new TransactionTemplate(transactionManager) : null;
            for (String key : orphanKeys) {
                Boolean removed = txTemplate != null
                        ? txTemplate.execute(status -> removeSingleOrphanInTx(key, cutoff))
                        : removeSingleOrphanInTx(key, cutoff);
                if (Boolean.TRUE.equals(removed)) {
                    cleaned++;
                }
            }
            if (cleaned > 0) {
                log.info("Cleaned {} orphan uploaded media file(s)", cleaned);
            }
            return cleaned;
        } catch (Exception e) {
            log.warn("Orphan upload cleanup skipped: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * PostgreSQL READ COMMITTED MVCC 경합 방지 (v2.26):
     * 1) uploaded_media 행을 FOR UPDATE SKIP LOCKED로 먼저 잠금 (진행 중인 요청 첨부 TX와 직렬화)
     * 2) 잠금 획득 후 별도 SELECT로 3개 참조 테이블을 최신 스냅샷으로 재검증
     * 3) 참조 0건일 때만 DB 행 삭제 및 트랜잭션 afterCommit 훅으로 물리 파일 삭제
     */
    private boolean removeSingleOrphanInTx(String key, java.sql.Timestamp cutoff) {
        List<String> locked = jdbcTemplate.queryForList(
                "SELECT storage_key FROM uploaded_media WHERE storage_key = ? AND created_at < ? FOR UPDATE SKIP LOCKED",
                String.class, key, cutoff);
        if (locked.isEmpty()) {
            return false;
        }
        Integer refCount = jdbcTemplate.queryForObject(
                "SELECT "
                        + "(SELECT COUNT(*) FROM request_assets WHERE storage_key = ?) + "
                        + "(SELECT COUNT(*) FROM content_requests WHERE thumb_image_url = '/api/v1/files/' || ?) + "
                        + "(SELECT COUNT(*) FROM proposal_scenes WHERE image_url = '/api/v1/files/' || ?) + "
                        + "(SELECT COUNT(*) FROM scenario_presets sp WHERE EXISTS ("
                        + "SELECT 1 FROM jsonb_array_elements(sp.preset_photos_json) elem "
                        + "WHERE elem->>'imageUrl' = '/api/v1/files/' || ?))",
                Integer.class, key, key, key, key);
        if (refCount != null && refCount > 0) {
            return false;
        }
        int removed = jdbcTemplate.update("DELETE FROM uploaded_media WHERE storage_key = ?", key);
        if (removed <= 0) {
            return false;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deleteQuietly(key);
                }
            });
        } else {
            deleteQuietly(key);
        }
        return true;
    }

    // ==========================================================================
    // 8. 디스크 용량 · ZIP-Bomb · 매직바이트 · 인코딩 검증 헬퍼
    // ==========================================================================

    /** 쓰기 전 디스크 가용 공간이 {@link #MIN_FREE_DISK_BYTES}(200MB) 미만이면 507 Insufficient Storage로 차단합니다. */
    private void ensureSufficientDiskSpace() {
        try {
            Files.createDirectories(rootDir);
            long usable = Files.getFileStore(rootDir).getUsableSpace();
            if (usable > 0 && usable < MIN_FREE_DISK_BYTES) {
                throw new ApiException(HttpStatus.INSUFFICIENT_STORAGE, "STORAGE_LOW_DISK",
                        "서버 저장 공간이 부족하여 파일을 업로드할 수 없습니다. 관리자에게 문의해 주세요.");
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception ignored) {
            // 파일시스템 용량 조회 실패 시 업로드 자체를 막지 않음
        }
    }

    /**
     * DOCX/HWPX ZIP 아카이브의 실제 스트림을 해제해 보며 엔트리 수·단일 크기·총 크기·XML 합산 크기를 실측 검증합니다.
     *
     * <p><b>왜 헤더의 {@code entry.getSize()}만 믿지 않고 실제 스트림을 읽어 확인하는가?</b>
     * 악성 ZIP은 중앙 디렉터리의 선언 크기({@code declared})를 작게 위조해 놓고 실제 deflate 스트림을 수 기가바이트로
     * 팽창시킬 수 있습니다. 따라서 선언 크기 1차 검사 후 스트림을 8KB씩 직접 읽으며 임계치 초과 시 즉시 중단합니다.
     */
    private static boolean isDocxArchiveWithinLimits(byte[] bytes) throws IOException {
        Path tmpZip = Files.createTempFile("cnsu-docx-chk-", ".zip");
        try {
            Files.write(tmpZip, bytes);
            int entries = 0;
            long totalActual = 0L;
            long totalXmlActual = 0L;
            byte[] buf = new byte[8192];
            try (java.util.zip.ZipFile zip = openZipWithFallback(tmpZip.toFile())) {
                java.util.Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry entry = en.nextElement();
                    entries++;
                    if (entries > MAX_DOCX_ENTRIES) {
                        return false;
                    }
                    String lowerName = entry.getName() == null ? "" : entry.getName().toLowerCase(Locale.ROOT);
                    boolean isXmlEntry = lowerName.endsWith(".xml") || lowerName.endsWith(".rels");
                    long entryLimit = isXmlEntry ? MAX_DOCX_XML_ENTRY_BYTES : MAX_DOCX_ENTRY_BYTES;
                    long declared = entry.getSize();
                    if (declared < 0 || declared > entryLimit) {
                        return false;
                    }
                    if (!entry.isDirectory()) {
                        long entryActual = 0L;
                        try (InputStream is = zip.getInputStream(entry)) {
                            int n;
                            while ((n = is.read(buf)) != -1) {
                                entryActual += n;
                                totalActual += n;
                                if (isXmlEntry) {
                                    totalXmlActual += n;
                                }
                                if (entryActual > entryLimit
                                        || totalActual > MAX_DOCX_UNCOMPRESSED_BYTES
                                        || totalXmlActual > MAX_DOCX_TOTAL_XML_BYTES) {
                                    return false;
                                }
                            }
                        }
                    }
                }
            }
            return entries > 0;
        } finally {
            Files.deleteIfExists(tmpZip);
        }
    }

    /** 상대 스토리지 키를 루트 디렉터리 기준으로 정규화하고, 루트 탈출({@code ../}) 시 400 예외를 던집니다. */
    private Path resolveSafePath(String key) {
        Path resolved = rootDir.resolve(key).normalize();
        if (!resolved.startsWith(rootDir)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STORAGE_KEY",
                    "허용되지 않은 파일 경로입니다.");
        }
        return resolved;
    }

    /** 만료 시각이 지난 Presigned 대기 토큰을 메모리 맵에서 정리합니다. */
    private void purgeExpiredTokens() {
        Instant now = Instant.now();
        pendingUploads.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }

    /** 업로드된 이미지 앞부분 바이트가 선언된 MIME 타입의 실제 파일 시그니처(JPEG/PNG/WebP)와 일치하는지 검사합니다. */
    private static boolean matchesImageMagic(byte[] bytes, String mime) {
        if ("image/jpeg".equals(mime) || "image/jpg".equals(mime)) {
            return bytes.length >= 3
                    && (bytes[0] & 0xFF) == 0xFF
                    && (bytes[1] & 0xFF) == 0xD8
                    && (bytes[2] & 0xFF) == 0xFF;
        }
        if ("image/png".equals(mime)) {
            return bytes.length >= 8
                    && (bytes[0] & 0xFF) == 0x89
                    && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                    && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A;
        }
        if ("image/webp".equals(mime)) {
            return bytes.length >= 12
                    && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
        }
        return false;
    }

    /** 파일명에서 마지막 점({@code .}) 이후의 소문자 확장자를 추출합니다 (확장자 없거나 선두 점이면 빈 문자열). */
    private static String extractExt(String fileName) {
        int idx = fileName.lastIndexOf('.');
        if (idx <= 0 || idx == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(idx).toLowerCase(Locale.ROOT);
    }

    /**
     * 첨부 문서 확장자와 실제 파일 선두 시그니처(매직바이트)가 일치하는지 검사합니다.
     * <ul>
     *   <li>{@code .pdf}: {@code %PDF-}</li>
     *   <li>{@code .docx}/{@code .hwpx}: ZIP 로컬 헤더({@code PK 03 04}) 또는 빈 아카이브({@code PK 05 06})</li>
     *   <li>{@code .hwp}: OLE2 복합 문서 헤더({@code D0 CF 11 E0})</li>
     *   <li>{@code .txt}/{@code .md}: {@link #isValidTextDocument}로 바이너리 위장(NUL 포함) 차단</li>
     * </ul>
     */
    private static boolean matchesDocumentMagic(byte[] bytes, String ext) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        return switch (ext) {
            case ".pdf" -> bytes.length >= 5
                    && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-';
            case ".docx", ".hwpx" -> bytes.length >= 4
                    && bytes[0] == 'P' && bytes[1] == 'K'
                    && ((bytes[2] == 0x03 && bytes[3] == 0x04) || (bytes[2] == 0x05 && bytes[3] == 0x06));
            case ".hwp" -> bytes.length >= 4
                    && (bytes[0] & 0xFF) == 0xD0 && (bytes[1] & 0xFF) == 0xCF
                    && (bytes[2] & 0xFF) == 0x11 && (bytes[3] & 0xFF) == 0xE0;
            case ".txt", ".md" -> isValidTextDocument(bytes);
            default -> false;
        };
    }

    /** UTF-16 Little-Endian BOM({@code FF FE}) 존재 여부 확인 (Windows 메모장 유니코드 저장 파일 지원) */
    private static boolean hasUtf16LeBom(byte[] bytes) {
        return bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE;
    }

    /** UTF-16 Big-Endian BOM({@code FE FF}) 존재 여부 확인 */
    private static boolean hasUtf16BeBom(byte[] bytes) {
        return bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF;
    }

    /**
     * 텍스트 문서({@code .txt}, {@code .md})가 실행 파일·이미지 등 바이너리를 위장한 파일이 아닌지 검사합니다.
     *
     * <p>UTF-16 BOM이 있으면 짝수 바이트 길이를 강제하고 디코딩 결과에 NUL 문자({@code \u0000})가 없는지 확인하며,
     * 일반 UTF-8/MS949 파일은 4KB 이후에 숨긴 바이너리 페이로드까지 잡기 위해 전체 버퍼에서 {@code 0x00} 바이트를 검사합니다.
     */
    private static boolean isValidTextDocument(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        if (hasUtf16LeBom(bytes) || hasUtf16BeBom(bytes)) {
            if (bytes.length % 2 != 0) {
                return false;
            }
            Charset cs = hasUtf16LeBom(bytes) ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16BE;
            String decoded = new String(bytes, 2, bytes.length - 2, cs);
            return decoded.indexOf('\u0000') < 0;
        }
        // UTF-8 / MS949 텍스트: 4KB 이후 NUL 바이트가 섞인 바이너리 위장 파일까지 전 버퍼 차단
        for (byte b : bytes) {
            if (b == 0x00) {
                return false;
            }
        }
        return true;
    }

    /**
     * 텍스트 문서를 UTF-16LE/BE BOM → 엄격한 UTF-8 → 한국어 MS949(CP949) 순서로 자동 판별해 디코딩합니다.
     *
     * <p>UTF-8 디코더에 {@link CodingErrorAction#REPORT}를 지정하여 한글 Windows에서 작성된
     * MS949 문서를 깨진 대체문자({@code })로 삼키지 않고 예외로 잡아 MS949로 정확히 복원합니다.
     * 선두 UTF-8 BOM({@code \uFEFF})도 제거해 첫 줄 팩트 비교 시 오동작을 막습니다.
     */
    static String decodeTextDocument(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        String text;
        if (hasUtf16LeBom(bytes) && bytes.length % 2 == 0) {
            text = new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        } else if (hasUtf16BeBom(bytes) && bytes.length % 2 == 0) {
            text = new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        } else {
            try {
                CharBuffer cb = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes));
                text = cb.toString();
            } catch (CharacterCodingException e) {
                // 한국어 레거시 MS949/CP949 .txt 문서 자동 복원 (v2.30)
                text = new String(bytes, Charset.forName("MS949"));
            }
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        return text;
    }

    /**
     * UI 표시용 원본 파일명에서 제어문자·유니코드 양방향 스푸핑 문자(RTLO 등)·OS 금지 경로 문자를 제거하고
     * 확장자를 보존한 채 최대 255자로 정리합니다.
     */
    private static String sanitizeDisplayName(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String cleaned = raw
                .replaceAll("[\\u0000-\\u001F\\u007F\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "")
                .replaceAll("[\\\\/:*?\"<>|]+", "_")
                .trim();
        if (cleaned.isEmpty()) {
            return fallback;
        }
        if (cleaned.length() <= 255) {
            return cleaned;
        }
        String ext = extractExt(cleaned);
        int maxBase = Math.max(1, 255 - ext.length());
        return cleaned.substring(0, maxBase) + ext;
    }

    /** 바이트 크기를 UI 표시용 문자열({@code "512 B"}, {@code "42.3 KB"}, {@code "2.1 MB"})로 포맷합니다. */
    public static String formatSizeLabel(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(Locale.US, "%.1f KB", kb);
        }
        return String.format(Locale.US, "%.1f MB", kb / 1024.0);
    }

    /** Presigned 발급 후 실제 PUT 수신 전까지 메모리에 보관하는 1회용 업로드 메타데이터 */
    private record PendingUpload(
            Long actorId,
            String fileKey,
            String contentType,
            long maxBytes,
            long issuedAtMs,
            Instant expiresAt
    ) {}
}
