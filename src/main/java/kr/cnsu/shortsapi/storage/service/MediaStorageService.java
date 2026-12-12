package kr.cnsu.shortsapi.storage.service;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import kr.cnsu.shortsapi.request.dto.PresignUploadRequestDto;
import kr.cnsu.shortsapi.request.dto.PresignUploadResponseDto;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartFile;

/**
 * 미디어·문서 스토리지 추상화 인터페이스.
 * - 기본 구현체는 로컬 파일시스템({@link LocalFileStorageService})입니다.
 * - 추후 Cloudflare R2 / AWS S3 / MinIO 오브젝트 스토리지 또는 서명 URL(Signed URL) 정책으로 전환할 때
 *   이 인터페이스 구현체만 교체하면 컨트롤러·파이프라인·프론트엔드는 무변경으로 동작합니다.
 */
public interface MediaStorageService {

    String backendName();

    Path rootDirectory();

    default PresignUploadResponseDto createPhotoPresign(Long actorId, PresignUploadRequestDto req, String baseOrigin) {
        return createPhotoPresign(req, baseOrigin);
    }

    PresignUploadResponseDto createPhotoPresign(PresignUploadRequestDto req, String baseOrigin);

    void receiveDirectUpload(String token, InputStream body, String contentType);

    StoredDocument storeDocument(MultipartFile file);

    LoadedFile loadFile(String category, String fileName);

    /** 내부 파이프라인(AI 클립·TTS 음성·썸네일·BGM)이 바이트 배열을 안전하게 저장합니다. */
    Path storeBytes(String storageKey, byte[] data);

    boolean exists(String storageKey);

    long sizeBytes(String storageKey);

    void deleteQuietly(String storageKey);

    StoredFileMeta resolvePhotoMetadata(String imageUrlOrKey);

    Path resolveManagedPath(String storageKey);

    /** 내장 공식 캠퍼스 사진(/samples/campus/*.jpg)의 실제 이미지 바이트를 안전하게 읽어옵니다 (v2.16). */
    default byte[] readBuiltInSampleBytes(String sampleUrl) {
        return null;
    }

    StorageUsageSnapshot inspectUsage();

    record StoredDocument(
            String id,
            String name,
            String sizeLabel,
            String storageKey,
            String extractedText,
            List<String> facts
    ) {}

    record LoadedFile(
            Resource resource,
            Path filePath,
            MediaType mediaType,
            String fileName,
            boolean inline
    ) {
        public LoadedFile(Resource resource, MediaType mediaType, String fileName, boolean inline) {
            this(resource, null, mediaType, fileName, inline);
        }
    }

    record StoredFileMeta(
            String storageKey,
            String mimeType,
            Long sizeBytes
    ) {}

    record StorageUsageSnapshot(
            String backend,
            String location,
            long totalBytes,
            long usableBytes,
            long uploadsBytes
    ) {}
}
