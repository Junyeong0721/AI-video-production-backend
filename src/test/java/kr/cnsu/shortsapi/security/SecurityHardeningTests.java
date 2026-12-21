package kr.cnsu.shortsapi.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import kr.cnsu.shortsapi.common.config.ApiRateLimitFilter;
import kr.cnsu.shortsapi.storage.service.ImageMetadataStripper;
import kr.cnsu.shortsapi.storage.service.MediaUrlSigner;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

/**
 * v2.13 핵심 보안 강화 모듈 3종의 순수 단위 테스트.
 *
 * <p>검증 대상 모듈:
 * <ul>
 *   <li>{@code MediaUrlSigner}: HMAC-SHA256 만료 서명 URL 발급·검증·변조 차단·DB 저장 전 쿼리 제거</li>
 *   <li>{@code ImageMetadataStripper}: JPEG/PNG/WebP 업로드 이미지의 GPS·EXIF·XMP·COM 메타데이터 무손실 바이너리 제거</li>
 *   <li>{@code ApiRateLimitFilter}: IP 및 엔드포인트(로그인·로컬 GPU 시안 생성)별 메모리 바운드 속도 제한</li>
 * </ul>
 *
 * <p>Spring 컨텍스트 없이 실행되므로 저수준 암호화·바이너리 파싱·서블릿 필터 불변식을 빠르게 회귀 검증한다.
 */
class SecurityHardeningTests {

    // ==========================================================================
    // 1. HMAC-SHA256 만료 서명 URL 발급·검증·변조 차단
    // ==========================================================================

    /**
     * 방어 대상 공격: 미디어 URL의 파일명/카테고리 변조(IDOR), 서명 위조, 만료된 서명 재사용(Replay) 공격을
     * {@code MediaUrlSigner}가 정확히 거부하고, 정적/외부 경로 보존 및 DB 저장 전 서명 쿼리 제거가 동작하는지 검증한다.
     */
    @Test
    void mediaUrlSignerSignsVerifiesRejectsTamperingAndStripsQueryCleanly() {
        SecretKey key = new SecretKeySpec(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        MediaUrlSigner signer = new MediaUrlSigner(key);

        String signed = signer.signUrl("/api/v1/files/videos/req-1-v1.mp4", 600L);
        assertThat(signed).startsWith("/api/v1/files/videos/req-1-v1.mp4?exp=").contains("&sig=");

        String query = signed.substring(signed.indexOf('?') + 1);
        long exp = Long.parseLong(query.split("&")[0].split("=")[1]);
        String sig = query.split("&")[1].split("=")[1];

        // 1) 정상 검증 통과
        assertThat(signer.verify("videos", "req-1-v1.mp4", exp, sig)).isTrue();
        // 2) 파일명/카테고리 변조 차단
        assertThat(signer.verify("videos", "req-2-v1.mp4", exp, sig)).isFalse();
        assertThat(signer.verify("photos", "req-1-v1.mp4", exp, sig)).isFalse();
        // 3) 서명 변조 차단
        assertThat(signer.verify("videos", "req-1-v1.mp4", exp, sig + "x")).isFalse();
        // 4) 만료 시각 과거 차단
        assertThat(signer.verify("videos", "req-1-v1.mp4", Instant.now().getEpochSecond() - 10L, sig)).isFalse();
        // 5) 외부/정적 경로는 서명 없이 원형 반환
        assertThat(signer.signUrl("/samples/campus-main.jpg", 600L)).isEqualTo("/samples/campus-main.jpg");
        // 6) DB 저장 전 쿼리 스트립
        assertThat(MediaUrlSigner.stripSignatureQuery(signed)).isEqualTo("/api/v1/files/videos/req-1-v1.mp4");
        assertThat(MediaUrlSigner.stripSignatureQuery("https://example.com/a?keep=1"))
                .isEqualTo("https://example.com/a?keep=1");
    }

    // ==========================================================================
    // 2. JPEG / PNG / WebP 무손실 메타데이터(EXIF·GPS·XMP·COM) 제거
    // ==========================================================================

    /**
     * 방어 대상 위협: 학생/교직원 업로드 사진에 포함된 촬영 위치(GPS), 카메라 시리얼, 작성자 정보(EXIF/COM/tEXt/XMP)가
     * 외부 노출되는 개인정보 유출을 막기 위해, JPEG/PNG/WebP 핵심 픽셀 구조는 유지한 채 민감 메타데이터 청크만
     * 무손실 제거하고 WebP VP8X 플래그 및 RIFF 전체 크기를 일관되게 갱신하는지 검증한다.
     */
    @Test
    void imageMetadataStripperRemovesJpegExifComPngExifTextAndWebpExifXmpLosslessly() throws Exception {
        // 1) JPEG: SOI + APP0(JFIF) + APP1(GPS EXIF) + COM(secret) + SOS(pixel payload) + EOI
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        jpeg.write(new byte[] { (byte) 0xFF, (byte) 0xD8 }); // SOI
        writeJpegSegment(jpeg, 0xE0, "JFIF\0\1\1".getBytes(StandardCharsets.ISO_8859_1)); // APP0 (보존)
        writeJpegSegment(jpeg, 0xE1, "Exif\0\0GPS_36.45_126.80".getBytes(StandardCharsets.UTF_8)); // APP1 (제거)
        writeJpegSegment(jpeg, 0xFE, "CAMERA_SERIAL_999".getBytes(StandardCharsets.UTF_8)); // COM (제거)
        jpeg.write(new byte[] { (byte) 0xFF, (byte) 0xDA, 0x00, 0x02, 0x11, 0x22, (byte) 0xFF, (byte) 0xD9 });

        byte[] cleanJpeg = ImageMetadataStripper.strip(jpeg.toByteArray(), "image/jpeg");
        String cleanJpegStr = new String(cleanJpeg, StandardCharsets.ISO_8859_1);
        assertThat(cleanJpeg[0] & 0xFF).isEqualTo(0xFF);
        assertThat(cleanJpeg[1] & 0xFF).isEqualTo(0xD8);
        assertThat(cleanJpegStr).contains("JFIF");
        assertThat(cleanJpegStr).doesNotContain("GPS_36.45_126.80");
        assertThat(cleanJpegStr).doesNotContain("CAMERA_SERIAL_999");

        // 2) PNG: signature + IHDR + eXIf + tEXt + IDAT + IEND
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        png.write(new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A });
        writePngChunk(png, "IHDR", new byte[13]);
        writePngChunk(png, "eXIf", "GPS_LAT_36".getBytes(StandardCharsets.UTF_8));
        writePngChunk(png, "tEXt", "Author\0Student".getBytes(StandardCharsets.UTF_8));
        writePngChunk(png, "IDAT", new byte[] { 1, 2, 3, 4 });
        writePngChunk(png, "IEND", new byte[0]);

        byte[] cleanPng = ImageMetadataStripper.strip(png.toByteArray(), "image/png");
        String cleanPngStr = new String(cleanPng, StandardCharsets.ISO_8859_1);
        assertThat(cleanPngStr).contains("IHDR").contains("IDAT").contains("IEND");
        assertThat(cleanPngStr).doesNotContain("eXIf").doesNotContain("GPS_LAT_36").doesNotContain("Author");

        // 3) WebP: RIFF + WEBP + VP8X(EXIF|XMP flags=0x0C) + VP8 + EXIF + XMP
        ByteArrayOutputStream webpBody = new ByteArrayOutputStream();
        webpBody.write("WEBP".getBytes(StandardCharsets.US_ASCII));
        byte[] vp8x = new byte[10];
        vp8x[0] = 0x0C; // EXIF(0x08) + XMP(0x04)
        writeRiffChunk(webpBody, "VP8X", vp8x);
        writeRiffChunk(webpBody, "VP8 ", new byte[] { 9, 8, 7, 6 });
        writeRiffChunk(webpBody, "EXIF", "GPS_SECRET".getBytes(StandardCharsets.UTF_8));
        writeRiffChunk(webpBody, "XMP ", "<xmp>secret</xmp>".getBytes(StandardCharsets.UTF_8));
        byte[] webpBytes = wrapRiff(webpBody.toByteArray());

        byte[] cleanWebp = ImageMetadataStripper.strip(webpBytes, "image/webp");
        String cleanWebpStr = new String(cleanWebp, StandardCharsets.ISO_8859_1);
        assertThat(cleanWebpStr).startsWith("RIFF").contains("WEBP").contains("VP8X").contains("VP8 ");
        assertThat(cleanWebpStr).doesNotContain("GPS_SECRET").doesNotContain("<xmp>secret</xmp>");
        // VP8X flags bit 0x0C cleared (byte at offset 12 + 8 = 20)
        assertThat(cleanWebp[20] & 0x0C).isZero();
        int declaredRiffSize = (cleanWebp[4] & 0xFF)
                | ((cleanWebp[5] & 0xFF) << 8)
                | ((cleanWebp[6] & 0xFF) << 16)
                | ((cleanWebp[7] & 0xFF) << 24);
        assertThat(declaredRiffSize).isEqualTo(cleanWebp.length - 8);
    }

    // ==========================================================================
    // 3. IP별 API 속도 제한(로그인 · GPU 시안 생성 전용 버킷)
    // ==========================================================================

    /**
     * 방어 대상 공격: 동일 IP에서의 반복 로그인 시도(크리덴셜 스터핑/브루트포스)가 임계치를 넘기면
     * HTTP 429({@code TOO_MANY_REQUESTS})와 {@code Retry-After} 헤더로 차단하고, 다른 IP는 독립 버킷으로 영향받지 않는지 검증한다.
     */
    @Test
    void apiRateLimitFilterReturns429WithRetryAfterWhenLimitExceeded() throws Exception {
        ApiRateLimitFilter filter = new ApiRateLimitFilter(true, 3, 2, 2, 5, new ObjectMapper());

        for (int i = 1; i <= 3; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            req.setRemoteAddr("192.0.2.50");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }

        // 4번째 요청은 429 TOO_MANY_REQUESTS + Retry-After 차단
        MockHttpServletRequest blockedReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        blockedReq.setRemoteAddr("192.0.2.50");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();
        filter.doFilter(blockedReq, blockedRes, new MockFilterChain());
        assertThat(blockedRes.getStatus()).isEqualTo(429);
        assertThat(blockedRes.getHeader("Retry-After")).isNotBlank();
        assertThat(blockedRes.getContentAsString()).contains("TOO_MANY_REQUESTS");

        // 다른 IP는 독립 버킷으로 정상 통과
        MockHttpServletRequest otherIpReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        otherIpReq.setRemoteAddr("192.0.2.51");
        MockHttpServletResponse otherIpRes = new MockHttpServletResponse();
        filter.doFilter(otherIpReq, otherIpRes, new MockFilterChain());
        assertThat(otherIpRes.getStatus()).isEqualTo(200);
    }

    /**
     * 방어 대상 공격: 로컬 LLM/GPU 연산 비용이 큰 시안 생성 엔드포인트({@code POST /requests/{id}/proposals})를
     * 집중 호출해 GPU 자원을 고갈시키는 DoS를 전용 Rate Limit 버킷으로 차단하되,
     * 가벼운 시안 선택({@code /select}) 등 하위 경로는 불필요하게 막지 않는지 검증한다.
     */
    @Test
    void proposalsEndpointHasItsOwnRateLimitToProtectLocalGpu() throws Exception {
        ApiRateLimitFilter filter = new ApiRateLimitFilter(true, 30, 10, 20, 2, 120, new ObjectMapper());
        for (int i = 1; i <= 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/requests/7/proposals");
            req.setRemoteAddr("192.0.2.60");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        MockHttpServletRequest blocked = new MockHttpServletRequest("POST", "/api/v1/requests/7/proposals");
        blocked.setRemoteAddr("192.0.2.60");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();
        filter.doFilter(blocked, blockedRes, new MockFilterChain());
        assertThat(blockedRes.getStatus()).isEqualTo(429);

        // 시안 수정·선택 같은 다른 요청 API에는 적용되지 않음
        MockHttpServletRequest select = new MockHttpServletRequest("POST", "/api/v1/requests/7/proposals/p1/select");
        select.setRemoteAddr("192.0.2.60");
        MockHttpServletResponse selectRes = new MockHttpServletResponse();
        filter.doFilter(select, selectRes, new MockFilterChain());
        assertThat(selectRes.getStatus()).isEqualTo(200);
    }

    // ==========================================================================
    // 4. 테스트용 이미지 바이너리(JPEG/PNG/RIFF) 조립 헬퍼
    // ==========================================================================

    /**
     * JPEG 세그먼트({@code 0xFF + 마커 + 2바이트 빅엔디안 길이 + 페이로드})를 출력 스트림에 기록한다.
     * JPEG 규격상 길이 필드에는 길이 자체 2바이트가 포함된다.
     */
    private static void writeJpegSegment(ByteArrayOutputStream out, int marker, byte[] payload) throws Exception {
        int len = payload.length + 2;
        out.write(0xFF);
        out.write(marker);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(payload);
    }

    /**
     * PNG 청크({@code 4바이트 빅엔디안 길이 + 4바이트 ASCII 타입 + 페이로드 + 4바이트 더미 CRC})를 기록한다.
     */
    private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] payload) throws Exception {
        int len = payload.length;
        out.write((len >>> 24) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(type.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.write(new byte[4]); // dummy CRC
    }

    /**
     * WebP/RIFF 청크({@code 4바이트 FourCC + 4바이트 리틀엔디안 길이 + 페이로드 + 홀수 길이 시 1바이트 0 패딩})를 기록한다.
     */
    private static void writeRiffChunk(ByteArrayOutputStream out, String fourCc, byte[] payload) throws Exception {
        out.write(fourCc.getBytes(StandardCharsets.US_ASCII));
        int len = payload.length;
        out.write(len & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 24) & 0xFF);
        out.write(payload);
        if ((len & 1) == 1) {
            out.write(0);
        }
    }

    /**
     * 조립된 WebP 본문 바이트 배열을 {@code RIFF} 매직 헤더와 리틀엔디안 본문 길이로 감싸 완전한 RIFF 컨테이너를 생성한다.
     */
    private static byte[] wrapRiff(byte[] body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 8);
        out.write("RIFF".getBytes(StandardCharsets.US_ASCII));
        int len = body.length;
        out.write(len & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 24) & 0xFF);
        out.write(body);
        return out.toByteArray();
    }
}
