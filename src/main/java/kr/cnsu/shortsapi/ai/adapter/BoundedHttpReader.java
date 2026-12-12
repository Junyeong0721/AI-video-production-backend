package kr.cnsu.shortsapi.ai.adapter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 외부 AI HTTP 응답을 OOM 없이 바운드된 크기로만 스트리밍 읽기하는 공용 유틸리티 (QA10 P1-1).
 * - Content-Length 선검사 + 64KB 청크 스트리밍 카운트 상한을 이중 적용해 초과 즉시 스트림을 닫고 차단합니다.
 */
public final class BoundedHttpReader {

    private static final int CHUNK_SIZE = 65_536;

    private BoundedHttpReader() {}

    public static byte[] readCapped(InputStream in, long maxBytes, String label) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(16_384);
        byte[] buf = new byte[CHUNK_SIZE];
        long total = 0L;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException(
                        label + " 스트림이 허용 상한(" + maxBytes + "B)을 초과해 즉시 중단했습니다.");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static BoundedResponse sendBytes(HttpClient client, HttpRequest request, long maxBytes)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (contentLength > maxBytes) {
                throw new IOException(
                        "외부 응답 크기(" + contentLength + "B)가 허용 상한(" + maxBytes + "B)을 초과했습니다.");
            }
            return new BoundedResponse(response.statusCode(), response.headers(),
                    readCapped(in, maxBytes, "외부 응답"));
        }
    }

    public static BoundedFileResponse sendToFile(
            HttpClient client, HttpRequest request, Path destination, long maxBytes)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (contentLength > maxBytes) {
                throw new IOException(
                        "외부 응답 크기(" + contentLength + "B)가 허용 상한(" + maxBytes + "B)을 초과했습니다.");
            }
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                return new BoundedFileResponse(status, response.headers(), 0L);
            }
            byte[] buf = new byte[CHUNK_SIZE];
            long total = 0L;
            try (OutputStream out = Files.newOutputStream(destination)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > maxBytes) {
                        throw new IOException(
                                "외부 영상 스트림이 허용 상한(" + maxBytes + "B)을 초과해 즉시 중단했습니다.");
                    }
                    out.write(buf, 0, n);
                }
            }
            return new BoundedFileResponse(status, response.headers(), total);
        }
    }

    public static String sendString(HttpClient client, HttpRequest request, long maxBytes)
            throws IOException, InterruptedException {
        BoundedResponse res = sendBytes(client, request, maxBytes);
        return new String(res.body(), StandardCharsets.UTF_8);
    }

    public record BoundedResponse(int statusCode, java.net.http.HttpHeaders headers, byte[] body) {
        public String bodyAsString() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    public record BoundedFileResponse(int statusCode, java.net.http.HttpHeaders headers, long bytesWritten) {}
}
