package com.portfolio.ratelimiter.playground;

import com.portfolio.ratelimiter.playground.CallResult.Header;
import com.portfolio.ratelimiter.playground.CallResult.Outcome;
import java.io.ByteArrayOutputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Sends exactly one GET to one fixed URL per call. No caller can influence the method, URL or
 * headers, so this cannot act as a proxy.
 *
 * <p><b>One call must be at most one request</b>, because each request consumes quota. By default
 * {@link HttpClient} silently re-sends a GET when the server closes the connection without
 * answering. The only switch is the JVM-wide {@value #RETRY_LIMIT} (attempts, default 5), which
 * the JDK reads once; {@link #disableAutomaticRetries()} must run before the first HttpClient is
 * created, and the constructor refuses to work without it. Redirects are never followed.
 */
final class BackendClient implements AutoCloseable {

    static final String PATH = "/api/v1/demo/resource";
    static final String RETRY_LIMIT = "jdk.httpclient.redirects.retrylimit";

    private final HttpClient http;
    private final URI target;
    private final int maxBodyBytes;

    static void disableAutomaticRetries() {
        System.setProperty(RETRY_LIMIT, "1");
    }

    BackendClient(URI baseUrl, Duration connectTimeout, int maxBodyBytes) {
        if (!"1".equals(System.getProperty(RETRY_LIMIT))) {
            throw new IllegalStateException(RETRY_LIMIT + " must be 1, otherwise one request could be sent twice");
        }
        this.target = baseUrl.resolve(PATH);
        this.maxBodyBytes = maxBodyBytes;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(connectTimeout)
                .build();
    }

    /** @param runStart {@link System#nanoTime()} at the start of the run */
    CallResult call(int seq, String apiKey, Duration timeout, long runStart) {
        AtomicReference<HttpResponse.ResponseInfo> seen = new AtomicReference<>();
        HttpRequest request = HttpRequest.newBuilder(target)
                .header("X-API-Key", apiKey)
                .header("Accept", "application/json")
                .GET().build();
        long started = System.nanoTime();
        CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(request, info -> {
            seen.set(info);
            return new CappedBody(maxBodyBytes);
        });
        Outcome outcome;
        byte[] body = null;
        try {
            // Waiting on the future, unlike HttpRequest.timeout, also bounds a slow body.
            body = future.get(timeout.toNanos(), TimeUnit.NANOSECONDS).body();
            outcome = Outcome.RESPONSE;
        } catch (TimeoutException e) {
            future.cancel(true);
            outcome = Outcome.TIMEOUT;
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            outcome = Outcome.CONNECTION_LOST;
        } catch (ExecutionException e) {
            outcome = classify(e);
        }
        long finished = System.nanoTime();

        // Status and headers belong to a result only if the response was otherwise sound.
        HttpResponse.ResponseInfo info =
                outcome == Outcome.RESPONSE || outcome == Outcome.RESPONSE_TOO_LARGE ? seen.get() : null;
        return new CallResult(seq, outcome,
                info == null ? null : info.statusCode(),
                info == null ? List.of() : headers(info, apiKey),
                body == null ? null : redact(new String(body, StandardCharsets.UTF_8), apiKey),
                millis(started - runStart), millis(finished - runStart));
    }

    static double millis(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }

    private static Outcome classify(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof BodyTooLargeException) {
                return Outcome.RESPONSE_TOO_LARGE;
            }
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException) {
                return Outcome.CONNECTION_FAILED;
            }
        }
        return Outcome.CONNECTION_LOST;
    }

    private static List<Header> headers(HttpResponse.ResponseInfo info, String apiKey) {
        List<Header> headers = new ArrayList<>();
        info.headers().map().forEach((name, values) ->
                values.forEach(value -> headers.add(new Header(name, redact(value, apiKey)))));
        return headers;
    }

    /** RateGuard never echoes keys; this keeps a misconfigured target from leaking one to the browser. */
    private static String redact(String text, String apiKey) {
        return text.replace(apiKey, "[key removed by playground]");
    }

    /** Drops connections of cancelled requests too, instead of waiting for them. */
    @Override
    public void close() {
        http.shutdownNow();
    }

    private static final class BodyTooLargeException extends RuntimeException {
        BodyTooLargeException() {
            super("response body too large", null, false, false);
        }
    }

    /** Collects the body, cancelling the transfer as soon as it exceeds the limit. */
    private static final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        CappedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (result.isDone()) {
                    return;
                }
                if (bytes.size() + buffer.remaining() > limit) {
                    subscription.cancel();
                    result.completeExceptionally(new BodyTooLargeException());
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable t) {
            result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
