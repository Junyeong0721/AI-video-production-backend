package kr.cnsu.shortsapi.ai.adapter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 외부 AI HTTP 응답을 OOM 및 무한 바디 블로킹(JDK-8258397) 없이 바운드된 크기·시간으로 스트리밍 읽기하는 공용 유틸리티.
 *
 * <p>외부 Kling API(JSON 제출·상태 폴링, 생성 MP4 다운로드) 및 Ollama 등 외부 HTTP 호출에서 공통으로 사용됩니다.
 * JDK 표준 {@link HttpClient#send}는 응답 헤더까지만 {@code HttpRequest.timeout()}을 적용하고
 * 본문 스트리밍 도중 상대 서버가 느리게 보내거나 멈추면 무한 대기할 수 있는 문제(JDK-8258397)가 있어,
 * 아래 3중 방어를 동시에 적용합니다.
 * <ul>
 *   <li><b>Content-Length 사전 차단</b>: 헤더에 선언된 크기가 {@code maxBytes}를 초과하면 본문을 받기 전에 즉시 구독 취소</li>
 *   <li><b>Flow.Subscriber 청크 카운트 상한</b>: {@code Transfer-Encoding: chunked}처럼 Content-Length가 없거나 위조된 응답도
 *       청크당 {@code request(1)} 백프레셔로 누적 바이트를 실시간 검사해 초과 즉시 스트림 중단</li>
 *   <li><b>전체 본문 완료 데드라인</b>: {@code sendAsync + future.get(deadlineMs)}로 헤더+본문 전체 소요 시간을 제한하고,
 *       초과 시 {@code subscription.cancel()}과 임시 파일 삭제까지 자동 정리</li>
 * </ul>
 */
public final class BoundedHttpReader {

    /** 일반 InputStream 읽기 시 사용하는 청크 버퍼 크기 (64KB). */
    private static final int CHUNK_SIZE = 65_536;
    /** HttpRequest에 별도 timeout이 없을 때 적용하는 전체 본문 수신 데드라인 기본값 (120초). */
    private static final long DEFAULT_DEADLINE_MS = 120_000L;

    private BoundedHttpReader() {}

    // ==========================================================================
    // 1. 공개 스트리밍 읽기 진입점 (InputStream / 메모리 바이트 / 파일 / UTF-8 문자열)
    // ==========================================================================

    /**
     * 일반 {@link InputStream}을 지정된 최대 바이트 상한 이내로 안전하게 읽어 메모리 배열로 반환합니다.
     * 상한을 1바이트라도 초과하는 즉시 {@link IOException}을 던져 힙 OOM을 방지합니다.
     *
     * @param in       읽을 입력 스트림 (null이면 빈 배열 반환)
     * @param maxBytes 허용 최대 바이트 수
     * @param label    오류 메시지에 표시할 스트림 용도 라벨
     * @return 상한 이내로 읽은 전체 바이트 배열
     */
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

    /**
     * HTTP 요청을 전송하고 응답 본문을 최대 {@code maxBytes} 이내로 메모리({@code byte[]})에 수신합니다.
     * Kling JSON 제출·폴링 응답(10MB 상한)이나 소용량 바이너리 응답에 사용합니다.
     */
    public static BoundedResponse sendBytes(HttpClient client, HttpRequest request, long maxBytes)
            throws IOException, InterruptedException {
        long deadlineMs = resolveDeadlineMs(request);
        // 타임아웃/중단 시점과 BodyHandler 콜백 실행 시점 간 레이스 컨디션을 막기 위한 공유 상태
        AtomicBoolean aborted = new AtomicBoolean(false);
        AtomicReference<CancellableSubscriber<?>> activeSub = new AtomicReference<>();
        HttpResponse.BodyHandler<byte[]> handler = responseInfo -> {
            if (aborted.get()) {
                return new FailingBodySubscriber<>(new IOException("외부 HTTP 요청이 중단되었습니다."));
            }
            long contentLength = responseInfo.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (contentLength > maxBytes) {
                IOException ex = new IOException(
                        "외부 응답 크기(" + contentLength + "B)가 허용 상한(" + maxBytes + "B)을 초과했습니다.");
                return new FailingBodySubscriber<>(ex);
            }
            BoundedBytesSubscriber sub = new BoundedBytesSubscriber(maxBytes, "외부 응답");
            activeSub.set(sub);
            // activeSub 등록 직전에 데드라인 만료가 발생했을 수 있으므로 한 번 더 확인해 누락 없이 취소
            if (aborted.get()) {
                sub.abort();
            }
            return sub;
        };
        HttpResponse<byte[]> response = executeWithDeadline(client, request, handler, aborted, activeSub, deadlineMs);
        return new BoundedResponse(response.statusCode(), response.headers(), response.body());
    }

    /**
     * HTTP 요청을 전송하고 대용량 응답 본문(Kling 생성 MP4 등)을 힙에 적재하지 않고
     * 지정된 파일 경로({@code destination})로 직접 스트리밍 저장합니다.
     *
     * <p>2xx 외 상태 코드(301/302 리다이렉트, 4xx/5xx 에러)는 디스크에 쓰지 않고
     * {@link DiscardingZeroSubscriber}로 본문을 즉시 버리며, 전송 도중 오류가 나면
     * 불완전하게 쓰인 대상 파일을 조용히 삭제해 잔여 쓰레기 파일을 남기지 않습니다.
     */
    public static BoundedFileResponse sendToFile(
            HttpClient client, HttpRequest request, Path destination, long maxBytes)
            throws IOException, InterruptedException {
        long deadlineMs = resolveDeadlineMs(request);
        AtomicBoolean aborted = new AtomicBoolean(false);
        AtomicReference<CancellableSubscriber<?>> activeSub = new AtomicReference<>();
        HttpResponse.BodyHandler<Long> handler = responseInfo -> {
            if (aborted.get()) {
                return new FailingBodySubscriber<>(new IOException("외부 HTTP 요청이 중단되었습니다."));
            }
            long contentLength = responseInfo.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (contentLength > maxBytes) {
                IOException ex = new IOException(
                        "외부 응답 크기(" + contentLength + "B)가 허용 상한(" + maxBytes + "B)을 초과했습니다.");
                return new FailingBodySubscriber<>(ex);
            }
            int status = responseInfo.statusCode();
            // 리다이렉트(3xx)나 오류(4xx/5xx) 응답 본문을 영상 파일 경로에 덮어쓰지 않도록 즉시 폐기
            if (status < 200 || status >= 300) {
                return new DiscardingZeroSubscriber();
            }
            BoundedFileSubscriber sub = new BoundedFileSubscriber(destination, maxBytes);
            activeSub.set(sub);
            if (aborted.get()) {
                sub.abort();
            }
            return sub;
        };
        try {
            HttpResponse<Long> response = executeWithDeadline(client, request, handler, aborted, activeSub, deadlineMs);
            long written = response.body() == null ? 0L : response.body();
            return new BoundedFileResponse(response.statusCode(), response.headers(), written);
        } catch (IOException | InterruptedException | RuntimeException e) {
            deleteQuietly(destination);
            throw e;
        }
    }

    /** {@link #sendBytes}로 응답을 수신한 뒤 UTF-8 문자열로 디코딩해 반환하는 편의 메서드. */
    public static String sendString(HttpClient client, HttpRequest request, long maxBytes)
            throws IOException, InterruptedException {
        BoundedResponse res = sendBytes(client, request, maxBytes);
        return new String(res.body(), StandardCharsets.UTF_8);
    }

    // ==========================================================================
    // 2. 데드라인 기반 비동기 실행 및 중단·임시파일 정리 유틸리티
    // ==========================================================================

    /** 요청에 지정된 timeout을 전체 본문 완료 데드라인(ms)으로 승계하고, 미지정 시 기본 120초를 반환합니다. */
    private static long resolveDeadlineMs(HttpRequest request) {
        if (request == null) {
            return DEFAULT_DEADLINE_MS;
        }
        return request.timeout()
                .map(Duration::toMillis)
                .filter(ms -> ms > 0L)
                .orElse(DEFAULT_DEADLINE_MS);
    }

    /**
     * {@link HttpClient#sendAsync}를 {@code future.get(deadlineMs)}로 감싸
     * 헤더 수신 이후 본문 전송 단계에서 무한 블로킹되는 문제(JDK-8258397)를 차단합니다.
     * 타임아웃·인터럽트·예외 발생 시 활성 스트림 구독까지 즉시 취소해 소켓·FD 누수를 방지합니다.
     */
    private static <T> HttpResponse<T> executeWithDeadline(
            HttpClient client,
            HttpRequest request,
            HttpResponse.BodyHandler<T> handler,
            AtomicBoolean aborted,
            AtomicReference<CancellableSubscriber<?>> activeSub,
            long deadlineMs
    ) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<T>> future = client.sendAsync(request, handler);
        try {
            return future.get(deadlineMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            abortActive(future, aborted, activeSub);
            throw new HttpTimeoutException("외부 HTTP 응답 본문 수신이 제한 시간(" + deadlineMs + "ms)을 초과했습니다.");
        } catch (InterruptedException e) {
            abortActive(future, aborted, activeSub);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            abortActive(future, aborted, activeSub);
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            if (cause instanceof InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IOException("외부 HTTP 호출 중 오류가 발생했습니다: "
                    + (cause != null ? cause.getMessage() : e.getMessage()), cause);
        }
    }

    /** 중단 플래그 설정 → Future 취소 → 활성 Flow 구독 취소 순으로 진행 중인 HTTP 수신을 즉시 종료합니다. */
    private static void abortActive(
            CompletableFuture<?> future,
            AtomicBoolean aborted,
            AtomicReference<CancellableSubscriber<?>> activeSub
    ) {
        aborted.set(true);
        future.cancel(true);
        CancellableSubscriber<?> sub = activeSub.get();
        if (sub != null) {
            sub.abort();
        }
    }

    /** 오류·중단 복구 경로에서 불완전 임시 파일을 정리합니다 (정리 실패는 원 예외를 가리지 않도록 무시). */
    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // ignore cleanup failure
        }
    }

    // ==========================================================================
    // 3. Flow.BodySubscriber 구현체 (즉시 실패 / 폐기 / 메모리 상한 / 파일 상한)
    // ==========================================================================

    /** 외부 데드라인 초과나 중단 시 호출 스레드에서 구독을 능동 취소할 수 있는 Subscriber 확장 계약. */
    private interface CancellableSubscriber<T> extends HttpResponse.BodySubscriber<T> {
        void abort();
    }

    /** Content-Length 초과 또는 선중단 상태에서 본문을 전혀 읽지 않고 즉시 예외로 완료시키는 Subscriber. */
    private static final class FailingBodySubscriber<T> implements HttpResponse.BodySubscriber<T> {
        private final CompletableFuture<T> result = new CompletableFuture<>();

        FailingBodySubscriber(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public CompletionStage<T> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.cancel();
        }

        @Override
        public void onNext(List<ByteBuffer> item) {}

        @Override
        public void onError(Throwable throwable) {}

        @Override
        public void onComplete() {}
    }

    /** 파일 다운로드 요청에서 비-2xx 응답(리다이렉트/에러) 본문을 읽지 않고 0바이트로 즉시 완료시키는 Subscriber. */
    private static final class DiscardingZeroSubscriber implements HttpResponse.BodySubscriber<Long> {
        private final CompletableFuture<Long> result = CompletableFuture.completedFuture(0L);

        @Override
        public CompletionStage<Long> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.cancel();
        }

        @Override
        public void onNext(List<ByteBuffer> item) {}

        @Override
        public void onError(Throwable throwable) {}

        @Override
        public void onComplete() {}
    }

    /**
     * 응답 본문을 청크 단위로 받아 {@code maxBytes} 이내일 때만 메모리에 누적하는 Subscriber.
     * 모든 콜백과 {@link #abort()}를 {@code synchronized}로 직렬화하고 {@code request(1)}로
     * 청크를 한 번에 하나씩만 당겨 과도한 메모리 버퍼링과 스레드 경합을 막습니다.
     */
    private static final class BoundedBytesSubscriber implements CancellableSubscriber<byte[]> {
        private final long maxBytes;
        private final String label;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(16_384);
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile Flow.Subscription subscription;
        private long total = 0L;

        BoundedBytesSubscriber(long maxBytes, String label) {
            this.maxBytes = maxBytes;
            this.label = label;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public synchronized void onSubscribe(Flow.Subscription sub) {
            this.subscription = sub;
            if (closed.get()) {
                sub.cancel();
                return;
            }
            sub.request(1);
        }

        @Override
        public synchronized void onNext(List<ByteBuffer> items) {
            if (closed.get()) {
                return;
            }
            for (ByteBuffer bb : items) {
                int len = bb.remaining();
                if (len <= 0) {
                    continue;
                }
                if (total + len > maxBytes) {
                    closed.set(true);
                    Flow.Subscription sub = this.subscription;
                    if (sub != null) {
                        sub.cancel();
                    }
                    result.completeExceptionally(new IOException(
                            label + " 스트림이 허용 상한(" + maxBytes + "B)을 초과해 즉시 중단했습니다."));
                    return;
                }
                byte[] chunk = new byte[len];
                bb.get(chunk);
                out.write(chunk, 0, len);
                total += len;
            }
            Flow.Subscription sub = this.subscription;
            if (sub != null && !closed.get()) {
                sub.request(1);
            }
        }

        @Override
        public synchronized void onError(Throwable throwable) {
            closed.set(true);
            result.completeExceptionally(throwable);
        }

        @Override
        public synchronized void onComplete() {
            if (closed.compareAndSet(false, true)) {
                result.complete(out.toByteArray());
            }
        }

        @Override
        public synchronized void abort() {
            closed.set(true);
            Flow.Subscription sub = this.subscription;
            if (sub != null) {
                sub.cancel();
            }
            result.cancel(true);
        }
    }

    /**
     * 대용량 응답(외부 MP4 영상 등)을 청크 단위로 파일에 직접 스트리밍 기록하는 Subscriber.
     * 상한 초과·I/O 오류·데드라인 중단 시 출력 스트림을 닫고 부분 파일을 즉시 삭제해 손상된 파일 잔존을 방지합니다.
     */
    private static final class BoundedFileSubscriber implements CancellableSubscriber<Long> {
        private final Path destination;
        private final long maxBytes;
        private final CompletableFuture<Long> result = new CompletableFuture<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile Flow.Subscription subscription;
        private OutputStream out;
        private long total = 0L;

        BoundedFileSubscriber(Path destination, long maxBytes) {
            this.destination = destination;
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<Long> getBody() {
            return result;
        }

        @Override
        public synchronized void onSubscribe(Flow.Subscription sub) {
            this.subscription = sub;
            if (closed.get()) {
                sub.cancel();
                return;
            }
            try {
                this.out = Files.newOutputStream(destination);
                sub.request(1);
            } catch (IOException e) {
                fail(e);
            }
        }

        @Override
        public synchronized void onNext(List<ByteBuffer> items) {
            if (closed.get()) {
                return;
            }
            try {
                for (ByteBuffer bb : items) {
                    int len = bb.remaining();
                    if (len <= 0) {
                        continue;
                    }
                    if (total + len > maxBytes) {
                        fail(new IOException(
                                "외부 영상 스트림이 허용 상한(" + maxBytes + "B)을 초과해 즉시 중단했습니다."));
                        return;
                    }
                    byte[] chunk = new byte[len];
                    bb.get(chunk);
                    out.write(chunk, 0, len);
                    total += len;
                }
                Flow.Subscription sub = this.subscription;
                if (sub != null && !closed.get()) {
                    sub.request(1);
                }
            } catch (IOException e) {
                fail(e);
            }
        }

        @Override
        public synchronized void onError(Throwable throwable) {
            fail(throwable);
        }

        @Override
        public synchronized void onComplete() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                if (out != null) {
                    out.close();
                    out = null;
                }
                result.complete(total);
            } catch (IOException e) {
                deleteQuietly(destination);
                result.completeExceptionally(e);
            }
        }

        @Override
        public synchronized void abort() {
            closed.set(true);
            Flow.Subscription sub = this.subscription;
            if (sub != null) {
                sub.cancel();
            }
            closeQuietly();
            deleteQuietly(destination);
            result.cancel(true);
        }

        /** 구독 취소·스트림 종료·부분 파일 삭제를 원자적으로 수행한 뒤 Future를 예외 완료합니다. */
        private void fail(Throwable error) {
            closed.set(true);
            Flow.Subscription sub = this.subscription;
            if (sub != null) {
                sub.cancel();
            }
            closeQuietly();
            deleteQuietly(destination);
            result.completeExceptionally(error);
        }

        private void closeQuietly() {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // ignore
                } finally {
                    out = null;
                }
            }
        }
    }

    // ==========================================================================
    // 4. 응답 DTO 레코드
    // ==========================================================================

    /**
     * 메모리 수신 HTTP 응답 래퍼.
     *
     * @param statusCode HTTP 상태 코드
     * @param headers    응답 헤더 (리다이렉트 Location, Content-Type 검사 등에 사용)
     * @param body       상한 이내로 수신한 원본 바이트 배열
     */
    public record BoundedResponse(int statusCode, java.net.http.HttpHeaders headers, byte[] body) {
        /** 응답 바이트를 UTF-8 문자열로 변환해 반환합니다. */
        public String bodyAsString() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /**
     * 파일 스트리밍 수신 HTTP 응답 래퍼.
     *
     * @param statusCode   HTTP 상태 코드
     * @param headers      응답 헤더 (3xx Location, Content-Type 검증에 사용)
     * @param bytesWritten 파일에 실제로 기록된 총 바이트 수 (비-2xx 응답은 0)
     */
    public record BoundedFileResponse(int statusCode, java.net.http.HttpHeaders headers, long bytesWritten) {}
}
