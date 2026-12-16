package kr.cnsu.shortsapi.storage.service;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;

/**
 * 업로드 이미지(JPEG · PNG · WebP) 무손실 바이너리 메타데이터(EXIF GPS · 촬영기기 · XMP · 주석) 제거기 (v2.13).
 * - 픽셀 디코딩(ImageIO.read) 없이 컨테이너 세그먼트/청크 레벨에서만 동작하므로
 *   화질 저하 0%이며, Decompression Bomb(초고해상도 이미지 OOM) 공격에 원천적으로 안전합니다.
 */
public final class ImageMetadataStripper {

    private static final Set<String> PNG_STRIPPED_CHUNKS = Set.of("eXIf", "tEXt", "zTXt", "iTXt", "tIME");

    private ImageMetadataStripper() {}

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

    /** JPEG: 프로그레시브 다중 스캔 포함 APP1~APP15/COM 및 EOI 이후 꼬리 데이터 완전 제거 (v2.24) */
    static byte[] stripJpeg(byte[] data) {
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
            while (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= data.length) {
                break;
            }
            int marker = data[pos++] & 0xFF;

            if (marker == 0xD9) {
                if (!sawSos) {
                    throw new IllegalArgumentException("이미지 본문(SOS)이 없는 손상된 JPEG 파일입니다.");
                }
                out.write(0xFF);
                out.write(0xD9);
                return out.toByteArray();
            }
            if ((marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) {
                out.write(0xFF);
                out.write(marker);
                continue;
            }
            if (pos + 2 > data.length) {
                throw new IllegalArgumentException("손상되거나 잘린 JPEG 세그먼트 길이입니다.");
            }
            int segLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            if (segLen < 2 || pos + segLen > data.length) {
                throw new IllegalArgumentException("손상되거나 범위를 초과한 JPEG 세그먼트입니다.");
            }

            if (marker == 0xDA) {
                // SOS 헤더 복사 후 엔트로피 코딩 데이터 스캔(FF 00 바이트 스터핑·FF D0..D7 리스타트 마커 통과)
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

            boolean shouldStrip = (marker >= 0xE1 && marker <= 0xEF) || marker == 0xFE;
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

    /** PNG: eXIf, tEXt, zTXt, iTXt, tIME 보조 메타 청크만 제거 (IHDR/PLTE/IDAT/IEND/색상 청크 보존) */
    static byte[] stripPng(byte[] data) {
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
        while (pos + 12 <= data.length) {
            int chunkLen = ((data[pos] & 0xFF) << 24)
                    | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8)
                    | (data[pos + 3] & 0xFF);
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
                break;
            }
        }
        if (!sawIhdr || !sawIdat || !sawIend) {
            throw new IllegalArgumentException("필수 청크(IHDR/IDAT/IEND)가 누락된 손상된 PNG 파일입니다.");
        }
        return out.toByteArray();
    }

    /** WebP (RIFF): EXIF 및 XMP 청크 제거 후 RIFF 크기·VP8X 플래그 재계산 (이미지 청크 필수 검증 — v2.24) */
    static byte[] stripWebp(byte[] data) {
        if (data.length < 20
                || data[0] != 'R' || data[1] != 'I' || data[2] != 'F' || data[3] != 'F'
                || data[8] != 'W' || data[9] != 'E' || data[10] != 'B' || data[11] != 'P') {
            throw new IllegalArgumentException("유효한 WebP(RIFF) 컨테이너 구조가 아닙니다.");
        }
        ByteArrayOutputStream chunks = new ByteArrayOutputStream(data.length);
        int pos = 12;
        boolean strippedAny = false;
        boolean sawImageChunk = false;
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
                // VP8X 확장 헤더가 있는 경우 EXIF(0x08) · XMP(0x04) 플래그 비트 해제
                if ("VP8X".equals(fourCc) && copy.length >= 12) {
                    copy[8] = (byte) (copy[8] & ~0x0C);
                }
                chunks.write(copy, 0, copy.length);
            }
            pos += 8 + paddedInt;
        }
        if (pos != data.length || !sawImageChunk) {
            throw new IllegalArgumentException("이미지 데이터가 없거나 손상된 WebP 파일입니다.");
        }
        if (!strippedAny) {
            return data;
        }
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
