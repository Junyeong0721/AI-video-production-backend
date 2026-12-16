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
 * 로컬 파일 저장소 및 Presigned 호환 업로드 어댑터.
 * - S3/Cloudflare R2로 전환할 때 이 서비스 구현만 교체하면 컨트롤러·프론트는 무변경으로 동작합니다.
 * - 경로 역참조(../), 0바이트·허용 외 확장자·이미지/문서 매직바이트 위조·ZipBomb·docs 비인증 노출을 차단합니다.
 */
@Service
public class LocalFileStorageService implements MediaStorageService {

    private static final Logger log = LoggerFactory.getLogger(LocalFileStorageService.class);
    private static final long MAX_PHOTO_BYTES = 10L * 1024 * 1024;
    private static final long MAX_DOC_BYTES = 15L * 1024 * 1024;
    private static final long PRESIGN_TTL_SECONDS = 600L;
    private static final int MAX_PENDING_UPLOADS = 500;
    private static final int MAX_PENDING_PER_USER = 30;
    private static final long USAGE_CACHE_TTL_MS = 30_000L;
    private static final long MIN_FREE_DISK_BYTES = 200L * 1024 * 1024;
    private static final long MAX_DOCX_UNCOMPRESSED_BYTES = 32L * 1024 * 1024;
    private static final long MAX_DOCX_ENTRY_BYTES = 16L * 1024 * 1024;
    private static final long MAX_DOCX_XML_ENTRY_BYTES = 4L * 1024 * 1024;
    private static final long MAX_DOCX_TOTAL_XML_BYTES = 6L * 1024 * 1024;
    private static final int MAX_DOCX_ENTRIES = 200;

    static {
        // Apache POI ZipBomb / OOM 방어 한도 (15MB 실제 대학 입시요강·이미지 포함 DOCX 허용 + ZipBomb 차단 — v2.28)
        ZipSecureFile.setMinInflateRatio(0.01d);
        ZipSecureFile.setMaxEntrySize(MAX_DOCX_ENTRY_BYTES);
        ZipSecureFile.setMaxTextSize(1_000_000L);
        ZipSecureFile.setMaxFileCount(MAX_DOCX_ENTRIES);
    }

    private static final Map<String, String> PHOTO_MIME_TO_EXT = Map.of(
            "image/jpeg", ".jpg",
            "image/jpg", ".jpg",
            "image/png", ".png",
            "image/webp", ".webp"
    );
    private static final Set<String> ALLOWED_DOC_EXTS = Set.of(
            ".pdf", ".docx", ".hwp", ".hwpx", ".txt", ".md"
    );
    /** 공개 미디어 엔드포인트(/api/v1/files/**)는 사진·영상만 허용 (docs 및 .srt/.txt 비인증 노출 차단) */
    private static final Set<String> ALLOWED_PUBLIC_CATEGORIES = Set.of("photos", "videos");
    private static final Set<String> ALLOWED_PUBLIC_PHOTO_EXTS = Set.of(".jpg", ".jpeg", ".png", ".webp");
    /** videos/ 하위 공개 허용 확장자: UUID 기반 최종 MP4/WebM · 자동 추출 썸네일(.jpg) · TTS 미리듣기(.mp3). .srt/.wm.txt/docs는 차단 유지 */
    private static final Set<String> ALLOWED_PUBLIC_VIDEO_EXTS = Set.of(".mp4", ".webm", ".jpg", ".mp3");
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");
    private static final Pattern LINE_BULLET_PREFIX = Pattern.compile("^[#*\\->•▪▫\\s]+");

    private final Path rootDir;
    private final JdbcTemplate jdbcTemplate;
    private final PlatformTransactionManager transactionManager;
    private final TokenRevocationService tokenRevocationService;
    private final Map<String, PendingUpload> pendingUploads = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong cachedUploadsBytes = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicLong cachedUploadsAtMs = new java.util.concurrent.atomic.AtomicLong(0L);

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

    @Override
    public PresignUploadResponseDto createPhotoPresign(PresignUploadRequestDto req, String baseOrigin) {
        return createPhotoPresign(null, req, baseOrigin);
    }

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
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
        return new LoadedFile(new FileSystemResource(target), target, mediaType, fileName, true);
    }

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

    private static java.util.zip.ZipFile openZipWithFallback(java.io.File file) throws IOException {
        try {
            return new java.util.zip.ZipFile(file, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException | java.util.zip.ZipException utf8Err) {
            // JDK 17/21+ ZipFile은 잘못된 UTF-8 CEN 엔트리명을 ZipException으로 감싸 던지므로 함께 포착해 MS949 폴백 (v2.28)
            return new java.util.zip.ZipFile(file, java.nio.charset.Charset.forName("MS949"));
        }
    }

    private static String extractHwpxTextSafe(Path savedHwpx) {
        try {
            return extractHwpxTextFromFile(savedHwpx);
        } catch (Exception | ZipError e) {
            log.warn("Document text extraction fallback for ext=.hwpx: {}", e.getMessage());
            return null;
        }
    }

    /**
     * HWPX(OWPML ZIP) 내 Contents/section*.xml 본문 텍스트를 ZipFile 중앙 디렉터리 기반 안전 추출 (QA11 P2-2).
     * - ZipInputStream.closeEntry()의 스킵 엔트리 무제한 압축 해제(Zip-Bomb CPU DoS)를 원천 차단합니다.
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

    /**
     * 24시간 이상 어떤 요청에도 연결되지 않은 고아 업로드 사진을 주기적으로 회수합니다 (QA13 P2-7).
     */
    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 120_000L)
    public void scheduledCleanupOrphanUploads() {
        cleanupOrphanUploads(java.time.Duration.ofHours(24));
    }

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
                        + "(SELECT COUNT(*) FROM proposal_scenes WHERE image_url = '/api/v1/files/' || ?)",
                Integer.class, key, key, key);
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

    private Path resolveSafePath(String key) {
        Path resolved = rootDir.resolve(key).normalize();
        if (!resolved.startsWith(rootDir)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STORAGE_KEY",
                    "허용되지 않은 파일 경로입니다.");
        }
        return resolved;
    }

    private void purgeExpiredTokens() {
        Instant now = Instant.now();
        pendingUploads.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }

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

    private static String extractExt(String fileName) {
        int idx = fileName.lastIndexOf('.');
        if (idx <= 0 || idx == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(idx).toLowerCase(Locale.ROOT);
    }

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

    private static boolean hasUtf16LeBom(byte[] bytes) {
        return bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE;
    }

    private static boolean hasUtf16BeBom(byte[] bytes) {
        return bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF;
    }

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

    private record PendingUpload(
            Long actorId,
            String fileKey,
            String contentType,
            long maxBytes,
            long issuedAtMs,
            Instant expiresAt
    ) {}
}
