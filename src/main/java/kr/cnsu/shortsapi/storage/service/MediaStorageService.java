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
 *
 * <p><b>역할 및 확장성:</b>
 * <ul>
 *   <li>기본 구현체는 로컬 파일시스템 기반 {@link LocalFileStorageService}입니다.</li>
 *   <li>추후 Cloudflare R2 · AWS S3 · MinIO 같은 오브젝트 스토리지로 전환할 때
 *       이 인터페이스의 구현체만 교체하면 {@code UploadController}, {@code ContentRequestService},
 *       AI 영상 파이프라인, 프론트엔드를 수정하지 않고 그대로 유지할 수 있습니다.</li>
 * </ul>
 */
public interface MediaStorageService {

    // ==========================================================================
    // 1. 스토리지 메타 정보 조회
    // ==========================================================================

    /** 현재 활성 스토리지 백엔드 식별자 반환 (예: {@code "local"}, 향후 {@code "s3"}, {@code "r2"}) */
    String backendName();

    /** 관리 루트 디렉터리 경로 반환 (로컬 스토리지 기준 업로드 루트) */
    Path rootDirectory();

    // ==========================================================================
    // 2. 사진 Presigned 업로드 · 문서 첨부 · 공개 미디어 서빙
    // ==========================================================================

    /**
     * 요청자 식별자({@code actorId})를 바인딩해 사진 1회용 Presigned 업로드 정보를 발급합니다.
     * 소유자 기록({@code uploaded_media}) 및 사용자별 동시 업로드 제한을 적용할 때 사용합니다.
     */
    default PresignUploadResponseDto createPhotoPresign(Long actorId, PresignUploadRequestDto req, String baseOrigin) {
        return createPhotoPresign(req, baseOrigin);
    }

    /** 사진 1회용 Presigned 업로드 URL 및 저장 키를 발급합니다 (호환/테스트용 무소유자 오버로드). */
    PresignUploadResponseDto createPhotoPresign(PresignUploadRequestDto req, String baseOrigin);

    /** 1회용 Presigned 토큰으로 전송된 사진 바이너리 스트림을 검증·메타데이터 제거 후 저장합니다. */
    void receiveDirectUpload(String token, InputStream body, String contentType);

    /**
     * 입시 안내 문서(PDF · DOCX · HWP · HWPX · TXT · MD)를 검증·저장하고 본문 텍스트와 핵심 팩트를 추출합니다.
     * S03 제작 요청의 {@code POST /api/v1/requests/{id}/documents}에서 호출됩니다.
     */
    StoredDocument storeDocument(MultipartFile file);

    /** 공개 허용된 카테고리({@code photos}, {@code videos})와 파일명에 해당하는 리소스를 안전하게 로드합니다. */
    LoadedFile loadFile(String category, String fileName);

    // ==========================================================================
    // 3. 내부 파이프라인용 바이너리 저장 · 조회 · 삭제 및 운영 모니터링
    // ==========================================================================

    /** 내부 파이프라인(AI 클립·TTS 음성·썸네일·BGM)이 생성한 바이트 배열을 원자적으로 저장합니다. */
    Path storeBytes(String storageKey, byte[] data);

    /** 지정한 {@code storageKey}의 파일이 실제 존재하는지 확인합니다. */
    boolean exists(String storageKey);

    /** 지정한 {@code storageKey}의 파일 크기(바이트)를 반환하며, 없으면 0을 반환합니다. */
    long sizeBytes(String storageKey);

    /** 지정한 {@code storageKey}의 물리 파일을 삭제합니다 (실패해도 예외를 전파하지 않아 DB 트랜잭션을 깨지 않음). */
    void deleteQuietly(String storageKey);

    /** 사진 URL 또는 상대 키에서 DB {@code request_assets} 저장용 {@code (storageKey, mimeType, sizeBytes)}를 추출합니다. */
    StoredFileMeta resolvePhotoMetadata(String imageUrlOrKey);

    /** FFmpeg 합성기·SRT 생성기 등 내부 파이프라인이 경로 탈출 검증을 거쳐 안전하게 관리 경로를 해석합니다. */
    Path resolveManagedPath(String storageKey);

    /** 내장 공식 캠퍼스 샘플 사진({@code /samples/campus/*.jpg})의 바이트를 클래스패스에서 안전하게 읽어옵니다 (v2.16). */
    default byte[] readBuiltInSampleBytes(String sampleUrl) {
        return null;
    }

    /** 관리자 대시보드(S08) 헬스체크용 디스크 전체/가용 용량 및 업로드 누적 사용량 스냅샷을 조회합니다. */
    StorageUsageSnapshot inspectUsage();

    // ==========================================================================
    // 4. 스토리지 반환 값 객체 (Records)
    // ==========================================================================

    /**
     * 문서 첨부 완료 결과.
     *
     * @param id            문서 고유 ID ({@code doc-...})
     * @param name          화면에 표시할 정제된 원본 파일명
     * @param sizeLabel     사람이 읽기 쉬운 파일 크기 (예: {@code "1.4 MB"})
     * @param storageKey    비공개 저장 경로 키 ({@code docs/<uuid>.<ext>})
     * @param extractedText AI 프롬프트 보완·대본 생성에 활용되는 추출 본문 (최대 8,000자, 추출 불가 시 null)
     * @param facts         프론트 체크칩으로 제시할 핵심 요약 문장 목록 (최대 5개)
     */
    record StoredDocument(
            String id,
            String name,
            String sizeLabel,
            String storageKey,
            String extractedText,
            List<String> facts
    ) {}

    /**
     * 미디어 서빙을 위해 디스크에서 해석된 파일 리소스 정보.
     *
     * @param resource  Spring 응답용 리소스
     * @param filePath  Range 206 지연 오픈에 사용할 실제 로컬 경로 (오브젝트 스토리지 등에서는 null 가능)
     * @param mediaType 응답 {@code Content-Type}
     * @param fileName  {@code Content-Disposition}에 실릴 파일명
     * @param inline    브라우저 내 즉시 재생/표시 여부 ({@code true}: inline, {@code false}: attachment)
     */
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

    /**
     * DB {@code request_assets} 메타데이터 정합화용 사진 파일 속성.
     *
     * @param storageKey 로컬 관리 키 ({@code photos/...}), 외부/샘플 URL이면 null
     * @param mimeType   확장자 기반 MIME 타입 (예: {@code image/jpeg})
     * @param sizeBytes  로컬 파일 크기(바이트), 미존재 시 null
     */
    record StoredFileMeta(
            String storageKey,
            String mimeType,
            Long sizeBytes
    ) {}

    /**
     * 관리자 스토리지 사용량 스냅샷.
     *
     * @param backend      스토리지 백엔드 이름 ({@code "local"} 등)
     * @param location     물리 저장 루트 위치
     * @param totalBytes   파티션 전체 용량(바이트)
     * @param usableBytes  현재 쓰기 가능한 여유 용량(바이트)
     * @param uploadsBytes 업로드 디렉터리 누적 사용량(바이트, 캐시 반영)
     */
    record StorageUsageSnapshot(
            String backend,
            String location,
            long totalBytes,
            long usableBytes,
            long uploadsBytes
    ) {}
}
