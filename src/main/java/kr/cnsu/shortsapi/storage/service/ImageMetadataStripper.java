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
            return data;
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

    /** JPEG: APP1(EXIF/XMP), APP2~APP15, COM(0xFFFE) 세그먼트 제거 (APP0 JFIF 및 이미지 스캔 데이터 보존) */
    static byte[] stripJpeg(byte[] data) {
        if (data.length < 4 || (data[0] & 0xFF) != 0xFF || (data[1] & 0xFF) != 0xD8) {
            return data;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        out.write(0xFF);
        out.write(0xD8);

        int pos = 2;
        while (pos + 1 < data.length) {
            if ((data[pos] & 0xFF) != 0xFF) {
                // 비정형 스트림이면 안전하게 원본 유지
                return data;
            }
            while (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= data.length) {
                break;
            }
            int marker = data[pos++] & 0xFF;

            // SOS(0xDA) 이후는 엔트로피 코딩 이미지 본문 ~ EOI까지 통째로 복사
            if (marker == 0xDA) {
                out.write(0xFF);
                out.write(marker);
                out.write(data, pos, data.length - pos);
                return out.toByteArray();
            }
            // EOI(0xD9) 또는 길이 필드가 없는 마커(RST0~7, TEM)
            if (marker == 0xD9) {
                out.write(0xFF);
                out.write(marker);
                return out.toByteArray();
            }
            if ((marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) {
                out.write(0xFF);
                out.write(marker);
                continue;
            }
            if (pos + 2 > data.length) {
                return data;
            }
            int segLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            if (segLen < 2 || pos + segLen > data.length) {
                return data;
            }

            boolean shouldStrip = (marker >= 0xE1 && marker <= 0xEF) || marker == 0xFE;
            if (!shouldStrip) {
                out.write(0xFF);
                out.write(marker);
                out.write(data, pos, segLen);
            }
            pos += segLen;
        }
        return out.toByteArray();
    }

    /** PNG: eXIf, tEXt, zTXt, iTXt, tIME 보조 메타 청크만 제거 (IHDR/PLTE/IDAT/IEND/색상 청크 보존) */
    static byte[] stripPng(byte[] data) {
        if (data.length < 16
                || (data[0] & 0xFF) != 0x89 || data[1] != 'P' || data[2] != 'N' || data[3] != 'G'
                || data[4] != 0x0D || data[5] != 0x0A || data[6] != 0x1A || data[7] != 0x0A) {
            return data;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        out.write(data, 0, 8);
        int pos = 8;
        while (pos + 12 <= data.length) {
            int chunkLen = ((data[pos] & 0xFF) << 24)
                    | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8)
                    | (data[pos + 3] & 0xFF);
            if (chunkLen < 0 || (long) pos + 12L + chunkLen > data.length) {
                return data;
            }
            String type = new String(data, pos + 4, 4, StandardCharsets.US_ASCII);
            int totalChunkBytes = 12 + chunkLen;
            if (!PNG_STRIPPED_CHUNKS.contains(type)) {
                out.write(data, pos, totalChunkBytes);
            }
            pos += totalChunkBytes;
            if ("IEND".equals(type)) {
                break;
            }
        }
        return out.toByteArray();
    }

    /** WebP (RIFF): EXIF 및 XMP 청크 제거 후 RIFF 크기·VP8X 플래그 재계산 */
    static byte[] stripWebp(byte[] data) {
        if (data.length < 20
                || data[0] != 'R' || data[1] != 'I' || data[2] != 'F' || data[3] != 'F'
                || data[8] != 'W' || data[9] != 'E' || data[10] != 'B' || data[11] != 'P') {
            return data;
        }
        ByteArrayOutputStream chunks = new ByteArrayOutputStream(data.length);
        int pos = 12;
        boolean strippedAny = false;
        while (pos + 8 <= data.length) {
            String fourCc = new String(data, pos, 4, StandardCharsets.US_ASCII);
            int chunkSize = (data[pos + 4] & 0xFF)
                    | ((data[pos + 5] & 0xFF) << 8)
                    | ((data[pos + 6] & 0xFF) << 16)
                    | ((data[pos + 7] & 0xFF) << 24);
            if (chunkSize < 0) {
                return data;
            }
            int padded = chunkSize + (chunkSize & 1);
            if ((long) pos + 8L + padded > data.length) {
                return data;
            }
            if ("EXIF".equals(fourCc) || "XMP ".equals(fourCc)) {
                strippedAny = true;
            } else {
                byte[] copy = Arrays.copyOfRange(data, pos, pos + 8 + padded);
                // VP8X 확장 헤더가 있는 경우 EXIF(0x08) · XMP(0x04) 플래그 비트 해제
                if ("VP8X".equals(fourCc) && copy.length >= 12) {
                    copy[8] = (byte) (copy[8] & ~0x0C);
                }
                chunks.write(copy, 0, copy.length);
            }
            pos += 8 + padded;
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
