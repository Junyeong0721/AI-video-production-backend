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
 * - Content-Length 선검사 + Flow.Subscriber 청크 스트리밍 카운트 상한 + 전체 바디 완료 데드라인을 동시에 적용합니다.
 */
public final class BoundedHttpReader {

    private static final int CHUNK_SIZE = 65_536;
    private static final long DEFAULT_DEADLINE_MS = 120_000L;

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
        long deadlineMs = resolveDeadlineMs(request);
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
            if (aborted.get()) {
                sub.abort();
            }
            return sub;
        };
        HttpResponse<byte[]> response = executeWithDeadline(client, request, handler, aborted, activeSub, deadlineMs);
        return new BoundedResponse(response.statusCode(), response.headers(), response.body());
    }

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

    public static String sendString(HttpClient client, HttpRequest request, long maxBytes)
            throws IOException, InterruptedException {
        BoundedResponse res = sendBytes(client, request, maxBytes);
        return new String(res.body(), StandardCharsets.UTF_8);
    }

    private static long resolveDeadlineMs(HttpRequest request) {
        if (request == null) {
            return DEFAULT_DEADLINE_MS;
        }
        return request.timeout()
                .map(Duration::toMillis)
                .filter(ms -> ms > 0L)
                .orElse(DEFAULT_DEADLINE_MS);
    }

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

    private interface CancellableSubscriber<T> extends HttpResponse.BodySubscriber<T> {
        void abort();
    }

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

    public record BoundedResponse(int statusCode, java.net.http.HttpHeaders headers, byte[] body) {
        public String bodyAsString() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    public record BoundedFileResponse(int statusCode, java.net.http.HttpHeaders headers, long bytesWritten) {}
}
