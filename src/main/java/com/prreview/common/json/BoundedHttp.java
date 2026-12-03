package com.prreview.common.json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/** A size limit and a wall-clock deadline through the last response byte, without reader threads. */
public final class BoundedHttp {
    private BoundedHttp() {}

    public static HttpResponse<byte[]> send(HttpClient client, HttpRequest request, Duration timeout, int limit)
            throws Exception {
        var subscriber = new LimitedBody(limit);
        long started = System.nanoTime();
        var response = client.sendAsync(request, info -> subscriber);
        try {
            return response.get(Math.max(0, timeout.toNanos() - (System.nanoTime() - started)), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            throw new HttpTimeoutException("HTTP response deadline exceeded");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception cause) throw cause;
            throw new IOException("HTTP response failed", failed.getCause());
        } finally {
            subscriber.cancel();
            response.cancel(true);
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private boolean cancelled;
        LimitedBody(int limit) { this.limit = limit; }
        public CompletionStage<byte[]> getBody() { return result; }
        public synchronized void onSubscribe(Flow.Subscription value) {
            if (cancelled || subscription != null) value.cancel();
            else { subscription = value; value.request(1); }
        }
        public synchronized void onNext(List<ByteBuffer> buffers) {
            if (cancelled) return;
            for (var buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    result.completeExceptionally(new IOException("HTTP response exceeded the byte limit"));
                    cancel(); return;
                }
                byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        public synchronized void onError(Throwable failure) { result.completeExceptionally(failure); cancel(); }
        public synchronized void onComplete() { result.complete(bytes.toByteArray()); }
        synchronized void cancel() {
            cancelled = true;
            result.cancel(false);
            if (subscription != null) subscription.cancel();
        }
    }
}
