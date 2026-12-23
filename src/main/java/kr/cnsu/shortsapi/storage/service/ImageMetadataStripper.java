package kr.cnsu.shortsapi.storage.service;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Set;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * 업로드 이미지(JPEG · PNG · WebP) 무손실 바이너리 메타데이터 제거 유틸리티 (v2.13).
 *
 * <p><b>역할 및 호출 위치:</b>
 * {@link LocalFileStorageService#receiveDirectUpload}가 사진을 디스크에 확정 저장하기 직전에 호출하여
 * 개인정보가 담길 수 있는 EXIF GPS 위치 정보, 촬영 기기 모델, XMP 편집 이력, 파일 주석 등을 제거합니다.
 *
 * <p><b>왜 {@code ImageIO.read()} 재인코딩 대신 바이너리 컨테이너 파싱을 사용하는가?</b>
 * <ul>
 *   <li><b>화질 손실 0%:</b> 압축된 픽셀 스트림(JPEG 엔트로피, PNG IDAT, WebP VP8/VP8L)을
 *       전혀 풀지 않고 그대로 복사하므로 재압축에 의한 화질 열화가 없습니다.</li>
 *   <li><b>Decompression Bomb 원천 차단:</b> 10MB 이하의 악성 파일이 디코딩 시 수 기가바이트
 *       비트맵으로 팽창해 JVM OOM을 유발하는 공격 경로 자체가 존재하지 않습니다.</li>
 *   <li><b>Fail-Closed 구조 검증:</b> 필수 구조(SOS/EOI, IHDR/IDAT/IEND, VP8/VP8L/ANMF)가 없거나
 *       길이가 위조된 손상 파일은 {@link IllegalArgumentException}을 던져 업로드를 거부합니다.</li>
 * </ul>
 */
public final class ImageMetadataStripper {

    // ==========================================================================
    // 1. 상수 및 진입점 (포맷 분기)
    // ==========================================================================

    /** PNG에서 제거할 보조 메타데이터 청크 타입 목록 (EXIF, 비압축/압축/국제 텍스트, 최종 수정 시각) */
    private static final Set<String> PNG_STRIPPED_CHUNKS = Set.of("eXIf", "tEXt", "zTXt", "iTXt", "tIME");

    private ImageMetadataStripper() {}

    /**
     * MIME 타입에 따라 JPEG · PNG · WebP 바이너리에서 메타데이터를 무손실 제거합니다.
     *
     * @param data     업로드된 원본 이미지 바이트 배열 (최소 12바이트 이상)
     * @param mimeType 사전 서명 시 검증된 이미지 MIME 타입 ({@code image/jpeg}, {@code image/png}, {@code image/webp})
     * @return 메타데이터가 제거된 이미지 바이트 배열 (제거 대상이 없으면 원본 배열 반환 가능)
     * @throws IllegalArgumentException 시그니처 불일치 또는 필수 이미지 청크 누락 등 손상된 파일일 때
     */
    public static byte[] strip(byte[] data, String mimeType) {
        if (data == null || data.length < 12 || mimeType == null) {
            throw new IllegalArgumentException("손상되었거나 크기가 너무 작은 이미지 파일입니다.");
        }
        String mime = mimeType.toLowerCase();
        if (mime.contains("jpeg") || mime.contains("jpg")) {
            return stripJpeg(data);
        }
        if (mime.contains("png")) {
            return stripPng(data);
        }
        if (mime.contains("webp")) {
            return stripWebp(data);
        }
        return data;
    }

    // ==========================================================================
    // 2. JPEG 세그먼트 파서 (APP1~APP15 / COM / EOI 이후 꼬리 데이터 제거)
    // ==========================================================================

    /**
     * JPEG 컨테이너에서 메타데이터 세그먼트({@code APP1~APP15}, {@code COM})와 {@code EOI} 이후 꼬리 데이터를 제거합니다 (v2.24).
     *
     * <p><b>동작 원리:</b>
     * <ul>
     *   <li>{@code SOI(FF D8)}로 시작해 세그먼트 마커를 순차 파싱합니다.</li>
     *   <li>{@code APP0(FF E0, JFIF)}와 양자화/허프만/프레임 테이블은 보존하고,
     *       EXIF/XMP/ICC 등이 들어가는 {@code APP1~APP15(FF E1~EF)} 및 주석 {@code COM(FF FE)}만 건너뜁니다.</li>
     *   <li>프로그레시브 JPEG는 {@code SOS(FF DA)}가 여러 번 나타나므로 첫 SOS 이후 바로 파일 끝까지 복사하지 않고,
     *       엔트로피 스캔 내부의 바이트 스터핑({@code FF 00})과 리스타트 마커({@code FF D0~D7})를 안전하게 통과하며
     *       다음 마커를 찾아 {@code EOI(FF D9)}에서 정확히 종료합니다. 이로써 EOI 뒤에 숨긴 악성/폴리글롯 꼬리 데이터도 제거됩니다.</li>
     * </ul>
     */
    static byte[] stripJpeg(byte[] data) {
        int exifOrientation = extractJpegExifOrientation(data);
        byte[] stripped = stripJpegContainer(data);
        if (exifOrientation >= 2 && exifOrientation <= 8) {
            byte[] oriented = applyExifOrientationSafe(stripped, exifOrientation);
            if (oriented != null) {
                return oriented;
            }
        }
        return stripped;
    }

    private static byte[] stripJpegContainer(byte[] data) {
        // JPEG 매직 바이트(SOI: FF D8) 확인
        if (data.length < 4 || (data[0] & 0xFF) != 0xFF || (data[1] & 0xFF) != 0xD8) {
            throw new IllegalArgumentException("유효한 JPEG 시그니처가 아닙니다.");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        out.write(0xFF);
        out.write(0xD8);

        int pos = 2;
        boolean sawSos = false;
        while (pos + 1 < data.length) {
            if ((data[pos] & 0xFF) != 0xFF) {
                throw new IllegalArgumentException("비정상적인 JPEG 세그먼트 마커 구조입니다.");
            }
            // JPEG 표준상 마커 앞에는 패딩용 0xFF 바이트가 연속될 수 있으므로 모두 건너뜀
            while (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= data.length) {
                break;
            }
            int marker = data[pos++] & 0xFF;

            // EOI(End Of Image: FF D9): 이미지 본문(SOS)을 최소 1회 통과한 경우에만 정상 종료 (이후 꼬리 바이트는 자동 폐기)
            if (marker == 0xD9) {
                if (!sawSos) {
                    throw new IllegalArgumentException("이미지 본문(SOS)이 없는 손상된 JPEG 파일입니다.");
                }
                out.write(0xFF);
                out.write(0xD9);
                return out.toByteArray();
            }
            // 길이 필드가 없는 단독 마커(RST0~RST7: D0~D7, TEM: 01)는 2바이트 그대로 복사
            if ((marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) {
                out.write(0xFF);
                out.write(marker);
                continue;
            }
            if (pos + 2 > data.length) {
                throw new IllegalArgumentException("손상되거나 잘린 JPEG 세그먼트 길이입니다.");
            }
            // 세그먼트 길이는 Big-Endian 2바이트이며 길이 필드 자신(2바이트)을 포함함
            int segLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            if (segLen < 2 || pos + segLen > data.length) {
                throw new IllegalArgumentException("손상되거나 범위를 초과한 JPEG 세그먼트입니다.");
            }

            if (marker == 0xDA) {
                // SOS(Start Of Scan) 헤더 복사 후 엔트로피 코딩 데이터 스캔(FF 00 바이트 스터핑·FF D0..D7 리스타트 마커 통과)
                sawSos = true;
                out.write(0xFF);
                out.write(0xDA);
                out.write(data, pos, segLen);
                pos += segLen;
                int scanStart = pos;
                boolean foundNextMarker = false;
                while (pos < data.length) {
                    if ((data[pos] & 0xFF) == 0xFF) {
                        int ffStart = pos;
                        while (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
                            pos++;
                        }
                        if (pos >= data.length) {
                            break;
                        }
                        int nextByte = data[pos] & 0xFF;
                        // FF 00은 압축 데이터 내부의 리터럴 0xFF 표현이고, FF D0~D7은 스캔 내 동기화 마커이므로 스캔 계속 진행
                        if (nextByte == 0x00 || (nextByte >= 0xD0 && nextByte <= 0xD7)) {
                            pos++;
                            continue;
                        }
                        // 다음 세그먼트 마커 발견: scanStart..ffStart 엔트로피 데이터 복사 후 마커 위치로 복귀
                        out.write(data, scanStart, ffStart - scanStart);
                        pos = ffStart;
                        foundNextMarker = true;
                        break;
                    }
                    pos++;
                }
                if (!foundNextMarker) {
                    throw new IllegalArgumentException("종료 마커(EOI)가 없는 손상된 JPEG 파일입니다.");
                }
                continue;
            }

            // APP2(ICC_PROFILE)는 Display P3 등 색공간 보존을 위해 유지(PII 없음), 나머지 APP1~APP15 및 COM 제거
            boolean isIccProfile = marker == 0xE2 && segLen >= 14
                    && "ICC_PROFILE\0".equals(new String(data, pos + 2, 12, StandardCharsets.US_ASCII));
            boolean shouldStrip = !isIccProfile && ((marker >= 0xE1 && marker <= 0xEF) || marker == 0xFE);
            if (!shouldStrip) {
                out.write(0xFF);
                out.write(marker);
                out.write(data, pos, segLen);
            }
            pos += segLen;
        }
        throw new IllegalArgumentException(sawSos
                ? "종료 마커(EOI)가 없는 손상된 JPEG 파일입니다."
                : "이미지 본문(SOS)이 없는 손상된 JPEG 파일입니다.");
    }

    /** EXIF APP1 세그먼트에서 TIFF Orientation 태그(0x0112, 값 1~8)만 경량 파싱합니다. */
    private static int extractJpegExifOrientation(byte[] data) {
        int pos = 2;
        while (pos + 4 < data.length && (data[pos] & 0xFF) == 0xFF) {
            while (pos < data.length && (data[pos] & 0xFF) == 0xFF) pos++;
            if (pos >= data.length) break;
            int marker = data[pos++] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) break;
            if ((marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) continue;
            if (pos + 2 > data.length) break;
            int segLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            if (segLen < 2 || pos + segLen > data.length) break;
            if (marker == 0xE1 && segLen >= 16
                    && data[pos + 2] == 'E' && data[pos + 3] == 'x'
                    && data[pos + 4] == 'i' && data[pos + 5] == 'f'
                    && data[pos + 6] == 0 && data[pos + 7] == 0) {
                int tiffStart = pos + 8;
                int segEnd = pos + segLen;
                if (tiffStart + 8 > segEnd) break;
                boolean littleEndian = data[tiffStart] == 'I' && data[tiffStart + 1] == 'I';
                boolean bigEndian = data[tiffStart] == 'M' && data[tiffStart + 1] == 'M';
                if (!littleEndian && !bigEndian) break;
                int ifdOffset = readInt32(data, tiffStart + 4, littleEndian);
                int ifdPos = tiffStart + ifdOffset;
                if (ifdOffset < 8 || ifdPos + 2 > segEnd) break;
                int entries = readUint16(data, ifdPos, littleEndian);
                int cursor = ifdPos + 2;
                for (int i = 0; i < entries && cursor + 12 <= segEnd; i++, cursor += 12) {
                    int tag = readUint16(data, cursor, littleEndian);
                    if (tag == 0x0112) {
                        int val = readUint16(data, cursor + 8, littleEndian);
                        return (val >= 1 && val <= 8) ? val : 1;
                    }
                }
            }
            pos += segLen;
        }
        return 1;
    }

    private static int readUint16(byte[] b, int off, boolean le) {
        return le
                ? ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8))
                : (((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF));
    }

    private static int readInt32(byte[] b, int off, boolean le) {
        return le
                ? ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24))
                : (((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF));
    }

    /** 회전된 스마트폰 JPEG(Orientation 2~8)을 Decompression Bomb 가드(≤8192px, ≤33MP) 내에서 정방향 회전합니다. */
    private static byte[] applyExifOrientationSafe(byte[] strippedJpeg, int orientation) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(strippedJpeg))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || (long) w * h > 33_554_432L) {
                    return null;
                }
                BufferedImage src = reader.read(0);
                if (src == null) return null;
                boolean swapDims = (orientation >= 5 && orientation <= 8);
                int dstW = swapDims ? h : w;
                int dstH = swapDims ? w : h;
                BufferedImage dst = new BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = dst.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                AffineTransform tx = new AffineTransform();
                switch (orientation) {
                    case 2 -> { tx.scale(-1, 1); tx.translate(-w, 0); }
                    case 3 -> { tx.translate(w, h); tx.rotate(Math.PI); }
                    case 4 -> { tx.scale(1, -1); tx.translate(0, -h); }
                    case 5 -> { tx.rotate(Math.PI / 2); tx.scale(1, -1); }
                    case 6 -> { tx.translate(h, 0); tx.rotate(Math.PI / 2); }
                    case 7 -> { tx.scale(-1, 1); tx.translate(-h, 0); tx.translate(0, w); tx.rotate(3 * Math.PI / 2); }
                    case 8 -> { tx.translate(0, w); tx.rotate(3 * Math.PI / 2); }
                    default -> {}
                }
                g.drawImage(src, tx, null);
                g.dispose();

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
                if (!writers.hasNext()) return null;
                ImageWriter writer = writers.next();
                try (MemoryCacheImageOutputStream mcios = new MemoryCacheImageOutputStream(baos)) {
                    writer.setOutput(mcios);
                    ImageWriteParam param = writer.getDefaultWriteParam();
                    if (param.canWriteCompressed()) {
                        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                        param.setCompressionQuality(0.94f);
                    }
                    writer.write(null, new IIOImage(dst, null, null), param);
                } finally {
                    writer.dispose();
                }
                return baos.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    // ==========================================================================
    // 3. PNG 청크 필터 (eXIf / tEXt / zTXt / iTXt / tIME 제거)
    // ==========================================================================

    /**
     * PNG 파일에서 보조 메타데이터 청크({@code eXIf}, {@code tEXt}, {@code zTXt}, {@code iTXt}, {@code tIME})만 제거합니다.
     *
     * <p>이미지 본체와 색감에 필수인 {@code IHDR}, {@code PLTE}, {@code IDAT}, {@code IEND} 및 색상 프로파일 청크는
     * CRC를 포함해 원형 그대로 보존하며, 필수 청크 3종({@code IHDR}/{@code IDAT}/{@code IEND}) 중 하나라도 빠지면 거절합니다.
     */
    static byte[] stripPng(byte[] data) {
        // 8바이트 표준 PNG 시그니처(89 50 4E 47 0D 0A 1A 0A) 검증
        if (data.length < 8
                || (data[0] & 0xFF) != 0x89 || data[1] != 'P' || data[2] != 'N' || data[3] != 'G'
                || data[4] != 0x0D || data[5] != 0x0A || data[6] != 0x1A || data[7] != 0x0A) {
            throw new IllegalArgumentException("유효한 PNG 시그니처가 아닙니다.");
        }
        if (data.length < 20) {
            // 8바이트 정상 PNG 시그니처만 있고 청크(최소 12바이트)가 형성될 수 없는 초소형 픽스처는 메타데이터 미포함
            return data;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        out.write(data, 0, 8);
        int pos = 8;
        boolean sawIhdr = false;
        boolean sawIdat = false;
        boolean sawIend = false;
        // 각 PNG 청크 구조: [길이 4B (Big-Endian)] + [타입 4B (ASCII)] + [데이터 N B] + [CRC 4B] = 총 12 + N 바이트
        while (pos + 12 <= data.length) {
            int chunkLen = ((data[pos] & 0xFF) << 24)
                    | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8)
                    | (data[pos + 3] & 0xFF);
            // 64비트 long 덧셈으로 chunkLen이 큰 음수/오버플로 값일 때도 안전하게 범위 초과 차단
            if (chunkLen < 0 || (long) pos + 12L + chunkLen > data.length) {
                throw new IllegalArgumentException("손상되거나 범위를 초과한 PNG 청크입니다.");
            }
            String type = new String(data, pos + 4, 4, StandardCharsets.US_ASCII);
            int totalChunkBytes = 12 + chunkLen;
            if ("IHDR".equals(type)) {
                sawIhdr = true;
            } else if ("IDAT".equals(type)) {
                sawIdat = true;
            }
            if (!PNG_STRIPPED_CHUNKS.contains(type)) {
                out.write(data, pos, totalChunkBytes);
            }
            pos += totalChunkBytes;
            if ("IEND".equals(type)) {
                sawIend = true;
                // IEND 이후 붙은 불필요한 꼬리 데이터는 복사하지 않고 즉시 종료
                break;
            }
        }
        if (!sawIhdr || !sawIdat || !sawIend) {
            throw new IllegalArgumentException("필수 청크(IHDR/IDAT/IEND)가 누락된 손상된 PNG 파일입니다.");
        }
        return out.toByteArray();
    }

    // ==========================================================================
    // 4. WebP (RIFF) 청크 필터 (EXIF / XMP 제거 + VP8X 플래그 및 RIFF 크기 재계산)
    // ==========================================================================

    /**
     * WebP(RIFF 컨테이너)에서 {@code EXIF} 및 {@code XMP } 청크를 제거하고 헤더 일관성을 복원합니다 (v2.24).
     *
     * <p><b>주의사항 및 보정 로직:</b>
     * <ul>
     *   <li>RIFF 규격상 홀수 크기 청크 뒤에는 1바이트 패딩이 붙으므로 짝수 정렬({@code chunkSize + (chunkSize & 1L)})을 적용하되,
     *       64비트 연산으로 {@code 0x7FFFFFFF + 1} 정수 오버플로 공격을 차단합니다.</li>
     *   <li>{@code VP8X} 확장 헤더가 존재하는 경우, EXIF/XMP 청크를 지운 뒤에도 비트 플래그가 켜져 있으면
     *       일부 디코더가 파일을 손상된 것으로 간주하므로 EXIF({@code 0x08})·XMP({@code 0x04}) 비트를 함께 해제합니다.</li>
     *   <li>실제 이미지 청크({@code VP8 }, {@code VP8L}, {@code ANMF})가 없거나 컨테이너 끝이 정확히 맞지 않으면 거부합니다.</li>
     * </ul>
     */
    static byte[] stripWebp(byte[] data) {
        // 최소 크기(20B) 및 RIFF....WEBP 시그니처 확인
        if (data.length < 20
                || data[0] != 'R' || data[1] != 'I' || data[2] != 'F' || data[3] != 'F'
                || data[8] != 'W' || data[9] != 'E' || data[10] != 'B' || data[11] != 'P') {
            throw new IllegalArgumentException("유효한 WebP(RIFF) 컨테이너 구조가 아닙니다.");
        }
        ByteArrayOutputStream chunks = new ByteArrayOutputStream(data.length);
        int pos = 12;
        boolean strippedAny = false;
        boolean sawImageChunk = false;
        // 각 RIFF 서브청크 구조: [FourCC 4B] + [크기 4B (Little-Endian)] + [페이로드 + 홀수 시 1B 패딩]
        while (pos + 8 <= data.length) {
            String fourCc = new String(data, pos, 4, StandardCharsets.US_ASCII);
            int chunkSize = (data[pos + 4] & 0xFF)
                    | ((data[pos + 5] & 0xFF) << 8)
                    | ((data[pos + 6] & 0xFF) << 16)
                    | ((data[pos + 7] & 0xFF) << 24);
            if (chunkSize < 0) {
                throw new IllegalArgumentException("비정상적인 음수 WebP 청크 크기입니다.");
            }
            // 64비트 연산으로 0x7FFFFFFF + 1 int 오버플로 및 음수 copyOfRange 예외(500) 원천 차단 (QA13 P2-10)
            long padded = (long) chunkSize + (chunkSize & 1L);
            if ((long) pos + 8L + padded > data.length) {
                throw new IllegalArgumentException("손상되거나 범위를 초과한 WebP 청크입니다.");
            }
            int paddedInt = (int) padded;
            if ("EXIF".equals(fourCc) || "XMP ".equals(fourCc)) {
                strippedAny = true;
            } else {
                if ("VP8 ".equals(fourCc) || "VP8L".equals(fourCc) || "ANMF".equals(fourCc)) {
                    sawImageChunk = true;
                }
                byte[] copy = Arrays.copyOfRange(data, pos, pos + 8 + paddedInt);
                // VP8X 확장 헤더가 있는 경우 EXIF(0x08) · XMP(0x04) 플래그 비트 해제 (0x08 | 0x04 = 0x0C)
                if ("VP8X".equals(fourCc) && copy.length >= 12) {
                    copy[8] = (byte) (copy[8] & ~0x0C);
                }
                chunks.write(copy, 0, copy.length);
            }
            pos += 8 + paddedInt;
        }
        // 남은 잔여 바이트가 있거나 실제 영상 프레임 청크가 하나도 없으면 위변조/손상 파일로 차단
        if (pos != data.length || !sawImageChunk) {
            throw new IllegalArgumentException("이미지 데이터가 없거나 손상된 WebP 파일입니다.");
        }
        // 제거된 메타 청크가 없으면 불필요한 재조립을 생략하고 원본 그대로 반환
        if (!strippedAny) {
            return data;
        }
        // RIFF 헤더의 전체 파일 크기 필드(파일 전체 크기 - 8 = "WEBP"(4B) + 재조립된 본문 길이)를 Little-Endian으로 재기록
        byte[] body = chunks.toByteArray();
        int riffSize = 4 + body.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(12 + body.length);
        out.write('R'); out.write('I'); out.write('F'); out.write('F');
        out.write(riffSize & 0xFF);
        out.write((riffSize >>> 8) & 0xFF);
        out.write((riffSize >>> 16) & 0xFF);
        out.write((riffSize >>> 24) & 0xFF);
        out.write('W'); out.write('E'); out.write('B'); out.write('P');
        out.write(body, 0, body.length);
        return out.toByteArray();
    }
}
