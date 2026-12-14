package dev.minelink.velocity.relay;

import dev.minelink.velocity.BuildConstants;
import dev.minelink.velocity.config.MineLinkConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.helpers.NOPLogger;

public final class HasJoinedRelay implements AutoCloseable {

    public static final int MAX_PROFILE_BYTES = 64 * 1024;
    public static final String PROBE_QUERY =
        "username=MineLinkProbe&serverId=0000000000000000000000000000000000000000";
    private static final String USER_AGENT = "minelink/" + BuildConstants.VERSION;
    private static final byte[] EMPTY_BYTES = new byte[0];

    public record DemotedUpstream(String id, long remainingMs) {}

    public sealed interface Result permits Result.Match, Result.NoMatch, Result.Error {
        record Match(String upstream, UUID playerId, String username, byte[] body) implements Result {}
        record NoMatch() implements Result {}
        record Error(String summary) implements Result {}
    }

    public enum ProbeStatus {
        OK,
        WARN,
        FAIL
    }

    public record ProbeResult(
        String upstreamId,
        ProbeStatus status,
        int httpStatus,
        String detail,
        long latencyMs
    ) {
        public ProbeResult {
            Objects.requireNonNull(upstreamId, "upstreamId");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(detail, "detail");
        }
    }

    private sealed interface Outcome permits Outcome.Match, Outcome.NoMatch, Outcome.Error {
        record Match(ProfileValidator.ValidatedProfile profile, byte[] body) implements Outcome {}
        record NoMatch() implements Outcome {}
        record Error(String reason) implements Outcome {}
    }

    private static IOException bodyTooLarge() {
        return new IOException("200 body exceeds " + MAX_PROFILE_BYTES + " bytes");
    }

    private final ExecutorService httpExecutor;
    private final HttpClient httpClient;
    private final ScheduledThreadPoolExecutor scheduler;
    private final UpstreamMetrics metrics;
    private final UpstreamHealthTracker healthTracker;

    public HasJoinedRelay() {
        this(new UpstreamMetrics(), NOPLogger.NOP_LOGGER, System::nanoTime);
    }

    public HasJoinedRelay(UpstreamMetrics metrics) {
        this(metrics, NOPLogger.NOP_LOGGER, System::nanoTime);
    }

    public HasJoinedRelay(Logger logger) {
        this(new UpstreamMetrics(), logger, System::nanoTime);
    }

    public HasJoinedRelay(UpstreamMetrics metrics, Logger logger) {
        this(metrics, logger, System::nanoTime);
    }

    HasJoinedRelay(Logger logger, LongSupplier nanoClock) {
        this(new UpstreamMetrics(), logger, nanoClock);
    }

    HasJoinedRelay(UpstreamMetrics metrics, Logger logger, LongSupplier nanoClock) {
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.healthTracker = new UpstreamHealthTracker(logger, nanoClock);
        AtomicInteger httpIdx = new AtomicInteger(1);
        this.httpExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "minelink-upstream-" + httpIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofMillis(20_000))
            .executor(httpExecutor)
            .build();
        AtomicInteger timerIdx = new AtomicInteger(1);
        this.scheduler = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "minelink-timer-" + timerIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.scheduler.setRemoveOnCancelPolicy(true);
    }

    public UpstreamMetrics metrics() {
        return metrics;
    }

    public CompletableFuture<Result> fanOut(List<Upstream> upstreams, String rawQuery, MineLinkConfig config) {
        if (upstreams.isEmpty()) {
            return CompletableFuture.completedFuture(new Result.Error("no upstreams configured"));
        }
        List<Upstream> effectiveOrder = healthTracker.orderUpstreams(upstreams, config.demoteAfterFailures());
        FanOut fanOut = new FanOut(effectiveOrder, rawQuery, config);
        fanOut.start();
        return fanOut.future;
    }

    /**
     * Probes each upstream concurrently with a synthetic hasJoined request.
     * Results are never recorded into live login {@link UpstreamMetrics} or demotion state.
     */
    public CompletableFuture<List<ProbeResult>> probeAll(List<Upstream> upstreams, int timeoutMs) {
        if (upstreams.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        List<CompletableFuture<ProbeResult>> futures = new ArrayList<>(upstreams.size());
        for (Upstream upstream : upstreams) {
            futures.add(probe(upstream, timeoutMs));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]))
            .thenApply(ignored -> {
                List<ProbeResult> results = new ArrayList<>(futures.size());
                for (CompletableFuture<ProbeResult> f : futures) {
                    results.add(f.join());
                }
                return List.copyOf(results);
            });
    }

    private CompletableFuture<ProbeResult> probe(Upstream upstream, int timeoutMs) {
        long startNanos = System.nanoTime();
        URI uri;
        try {
            uri = URI.create(upstream.hasJoinedUrl() + "?" + PROBE_QUERY);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.completedFuture(
                new ProbeResult(upstream.id(), ProbeStatus.FAIL, -1, "invalid URI", 0L)
            );
        }

        int boundedTimeoutMs = Math.max(1, timeoutMs);
        HttpRequest request = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(Duration.ofMillis(boundedTimeoutMs))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build();

        CompletableFuture<HttpResponse<byte[]>> responseFuture =
            httpClient.sendAsync(request, responseInfo -> cancellingEmptySubscriber());

        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> bodyTimeout = scheduler.schedule(() -> {
            timedOut.set(true);
            responseFuture.cancel(true);
        }, boundedTimeoutMs, TimeUnit.MILLISECONDS);

        CompletableFuture<ProbeResult> mapped = responseFuture.handle((res, throwable) -> {
            bodyTimeout.cancel(false);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            if (throwable != null) {
                Throwable cause = unwrap(throwable);
                if (cause instanceof CancellationException) {
                    String reason = timedOut.get() ? "timeout" : "cancelled";
                    return new ProbeResult(upstream.id(), ProbeStatus.FAIL, -1, reason, elapsedMs);
                }
                if (cause instanceof HttpTimeoutException) {
                    return new ProbeResult(upstream.id(), ProbeStatus.FAIL, -1, "timeout", elapsedMs);
                }
                String msg = cause.getMessage();
                String reason = (msg == null || msg.isBlank()) ? cause.getClass().getSimpleName() : msg;
                return new ProbeResult(upstream.id(), ProbeStatus.FAIL, -1, reason, elapsedMs);
            }

            int status = res.statusCode();
            if (status == 204) {
                return new ProbeResult(upstream.id(), ProbeStatus.OK, 204, "204", elapsedMs);
            }
            if (status == 200) {
                return new ProbeResult(upstream.id(), ProbeStatus.WARN, 200, "200", elapsedMs);
            }
            return new ProbeResult(upstream.id(), ProbeStatus.FAIL, status, "status " + status, elapsedMs);
        });

        mapped.whenComplete((ignored, ex) -> {
            bodyTimeout.cancel(false);
            if (mapped.isCancelled()) {
                responseFuture.cancel(true);
            }
        });

        return mapped;
    }

    public List<DemotedUpstream> demotedUpstreams(MineLinkConfig config) {
        return healthTracker.demotedUpstreams(config.order(), config.demoteAfterFailures());
    }

    public void clearDemotions() {
        healthTracker.clear();
    }

    static boolean hasIpParam(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return false;
        }
        for (String part : rawQuery.split("&", -1)) {
            if (isIpParam(part)) {
                return true;
            }
        }
        return false;
    }

    static String stripIpParam(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return rawQuery;
        }
        String[] parts = rawQuery.split("&", -1);
        StringBuilder out = null;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (isIpParam(part)) {
                if (out == null) {
                    out = new StringBuilder(rawQuery.length());
                    for (int j = 0; j < i; j++) {
                        if (j > 0) {
                            out.append('&');
                        }
                        out.append(parts[j]);
                    }
                }
            } else if (out != null) {
                if (out.length() > 0) {
                    out.append('&');
                }
                out.append(part);
            }
        }
        return out != null ? out.toString() : rawQuery;
    }

    private static boolean isIpParam(String part) {
        int eq = part.indexOf('=');
        String rawKey = eq >= 0 ? part.substring(0, eq) : part;
        if ("ip".equals(rawKey)) {
            return true;
        }
        if (rawKey.indexOf('%') >= 0) {
            try {
                return "ip".equals(URLDecoder.decode(rawKey, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return false;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        httpExecutor.shutdownNow();
    }

    private CompletableFuture<Outcome> query(Upstream upstream, String rawQuery, MineLinkConfig config) {
        String effectiveQuery = config.stripIpUpstreams().contains(upstream.id())
            ? stripIpParam(rawQuery)
            : rawQuery;
        URI uri;
        try {
            String targetUrl = (effectiveQuery == null || effectiveQuery.isEmpty())
                ? upstream.hasJoinedUrl()
                : upstream.hasJoinedUrl() + "?" + effectiveQuery;
            uri = URI.create(targetUrl);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.completedFuture(new Outcome.Error("invalid URI"));
        }

        int boundedTimeoutMs = Math.max(1, config.upstreamTimeoutMs());
        HttpRequest request = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(Duration.ofMillis(boundedTimeoutMs))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build();

        CompletableFuture<HttpResponse<byte[]>> responseFuture =
            httpClient.sendAsync(request, boundedBodyHandler());

        AtomicBoolean timedOut = new AtomicBoolean(false);
        // Prior to JDK 26, HttpRequest.Builder.timeout() only covers up to response headers, not body completion.
        ScheduledFuture<?> bodyTimeout = scheduler.schedule(() -> {
            timedOut.set(true);
            responseFuture.cancel(true);
        }, boundedTimeoutMs, TimeUnit.MILLISECONDS);

        CompletableFuture<Outcome> mapped = responseFuture.handle((res, throwable) -> {
            bodyTimeout.cancel(false);
            if (throwable != null) {
                Throwable cause = unwrap(throwable);
                if (cause instanceof CancellationException) {
                    return timedOut.get()
                        ? new Outcome.Error("timeout")
                        : new Outcome.Error("cancelled");
                }
                if (cause instanceof HttpTimeoutException) {
                    return new Outcome.Error("timeout");
                }
                String msg = cause.getMessage();
                return new Outcome.Error(msg == null || msg.isBlank() ? cause.getClass().getSimpleName() : msg);
            }

            int status = res.statusCode();
            if (status == 204) {
                return new Outcome.NoMatch();
            }
            if (status != 200) {
                return new Outcome.Error("status " + status);
            }
            byte[] body = res.body();
            ProfileValidator.ValidatedProfile profile = ProfileValidator.parse(body);
            return profile != null
                ? new Outcome.Match(profile, body)
                : new Outcome.Error("invalid 200 profile body");
        });

        // CompletableFuture.handle() does not propagate cancel() back to HttpClient.sendAsync().
        mapped.whenComplete((ignored, ex) -> {
            bodyTimeout.cancel(false);
            if (mapped.isCancelled()) {
                responseFuture.cancel(true);
            }
        });

        return mapped;
    }

    private static HttpResponse.BodyHandler<byte[]> boundedBodyHandler() {
        return responseInfo -> {
            if (responseInfo.statusCode() != 200) {
                return cancellingEmptySubscriber();
            }
            long contentLength = responseInfo.headers().firstValueAsLong("content-length").orElse(-1L);
            if (contentLength > MAX_PROFILE_BYTES) {
                return failingSubscriber(bodyTooLarge());
            }
            return new BoundedByteArraySubscriber(MAX_PROFILE_BYTES);
        };
    }

    private static HttpResponse.BodySubscriber<byte[]> cancellingEmptySubscriber() {
        return new HttpResponse.BodySubscriber<>() {
            private final CompletableFuture<byte[]> cf = CompletableFuture.completedFuture(EMPTY_BYTES);

            @Override
            public CompletionStage<byte[]> getBody() {
                return cf;
            }

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.cancel();
            }

            @Override
            public void onNext(List<ByteBuffer> items) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        };
    }

    private static HttpResponse.BodySubscriber<byte[]> failingSubscriber(Throwable error) {
        return new HttpResponse.BodySubscriber<>() {
            private final CompletableFuture<byte[]> cf = CompletableFuture.failedFuture(error);

            @Override
            public CompletionStage<byte[]> getBody() {
                return cf;
            }

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.cancel();
            }

            @Override
            public void onNext(List<ByteBuffer> items) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        };
    }

    private static final class BoundedByteArraySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        BoundedByteArraySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer buf : items) {
                int remaining = buf.remaining();
                if (out.size() + remaining > maxBytes) {
                    subscription.cancel();
                    result.completeExceptionally(bodyTooLarge());
                    return;
                }
                byte[] chunk = new byte[remaining];
                buf.get(chunk);
                out.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(out.toByteArray());
        }
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    private final class FanOut {
        final List<Upstream> upstreams;
        final String rawQuery;
        final MineLinkConfig config;
        final CompletableFuture<Result> future = new CompletableFuture<>();
        final Map<String, CompletableFuture<Outcome>> inFlight = new LinkedHashMap<>();
        final Map<String, Long> inFlightStartNanos = new LinkedHashMap<>();
        final List<ScheduledFuture<?>> timers = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
        int launched = 0;
        int completed = 0;
        boolean done = false;

        FanOut(List<Upstream> upstreams, String rawQuery, MineLinkConfig config) {
            this.upstreams = upstreams;
            this.rawQuery = rawQuery;
            this.config = config;
        }

        void start() {
            synchronized (this) {
                timers.add(scheduler.schedule(this::onDeadline, config.deadlineMs(), TimeUnit.MILLISECONDS));
                launchNextLocked();
            }
        }

        private void onDeadline() {
            Result result;
            List<String> timedOutIds;
            List<CompletableFuture<Outcome>> toCancel;
            List<ScheduledFuture<?>> timersToCancel;
            Map<String, Long> timedOutLatencies = new LinkedHashMap<>();
            long nowNanos = System.nanoTime();
            synchronized (this) {
                if (done) {
                    return;
                }
                timedOutIds = new ArrayList<>(inFlight.keySet());
                for (String id : timedOutIds) {
                    errors.add(id + ": deadline");
                    Long started = inFlightStartNanos.get(id);
                    long elapsedMs = started != null ? TimeUnit.NANOSECONDS.toMillis(nowNanos - started) : config.deadlineMs();
                    timedOutLatencies.put(id, elapsedMs);
                }
                for (int i = launched; i < upstreams.size(); i++) {
                    errors.add(upstreams.get(i).id() + ": not reached");
                }
                toCancel = new ArrayList<>(inFlight.values());
                inFlight.clear();
                inFlightStartNanos.clear();
                timersToCancel = new ArrayList<>(timers);
                timers.clear();
                done = true;
                result = new Result.Error(String.join(", ", errors));
            }
            for (Map.Entry<String, Long> entry : timedOutLatencies.entrySet()) {
                metrics.recordError(entry.getKey(), "deadline", entry.getValue());
            }
            for (String id : timedOutIds) {
                healthTracker.recordFailure(id, "deadline", config.demoteAfterFailures(), config.demoteCooldownMs());
            }
            cancelAll(toCancel, timersToCancel);
            future.complete(result);
        }

        private void launchNextLocked() {
            if (done || launched >= upstreams.size()) {
                return;
            }
            Upstream upstream = upstreams.get(launched++);
            long startNanos = System.nanoTime();
            CompletableFuture<Outcome> call = query(upstream, rawQuery, config);
            inFlight.put(upstream.id(), call);
            inFlightStartNanos.put(upstream.id(), startNanos);

            AtomicBoolean advanced = new AtomicBoolean(false);
            Runnable advance = () -> {
                if (advanced.compareAndSet(false, true)) {
                    synchronized (this) {
                        launchNextLocked();
                    }
                }
            };

            call.whenCompleteAsync((outcome, ex) -> {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                Result finished = null;
                List<CompletableFuture<Outcome>> toCancel = List.of();
                List<ScheduledFuture<?>> timersToCancel = List.of();
                boolean shouldAdvance = false;
                boolean recordMetric = false;
                String errorReason = null;
                boolean recordSuccess = false;
                String failureReason = null;

                synchronized (this) {
                    inFlight.remove(upstream.id());
                    inFlightStartNanos.remove(upstream.id());
                    if (done) {
                        return;
                    }
                    recordMetric = true;
                    completed++;

                    if (outcome instanceof Outcome.Match match) {
                        recordSuccess = true;
                        toCancel = new ArrayList<>(inFlight.values());
                        inFlight.clear();
                        inFlightStartNanos.clear();
                        timersToCancel = new ArrayList<>(timers);
                        timers.clear();
                        done = true;
                        finished = new Result.Match(
                            upstream.id(),
                            match.profile().uuid(),
                            match.profile().name(),
                            match.body()
                        );
                    } else {
                        if (outcome instanceof Outcome.NoMatch) {
                            recordSuccess = true;
                        } else if (outcome instanceof Outcome.Error err) {
                            errorReason = err.reason();
                            errors.add(upstream.id() + ": " + errorReason);
                            if (!"cancelled".equals(errorReason)) {
                                failureReason = errorReason;
                            }
                        } else if (ex != null) {
                            Throwable cause = unwrap(ex);
                            String msg = cause.getMessage();
                            errorReason = (msg == null || msg.isBlank()) ? cause.getClass().getSimpleName() : msg;
                            errors.add(upstream.id() + ": " + errorReason);
                            if (!(cause instanceof CancellationException)) {
                                failureReason = errorReason;
                            }
                        }
                        shouldAdvance = true;
                        if (completed == upstreams.size()) {
                            timersToCancel = new ArrayList<>(timers);
                            timers.clear();
                            done = true;
                            finished = errors.isEmpty()
                                ? new Result.NoMatch()
                                : new Result.Error(String.join(", ", errors));
                        }
                    }
                }

                if (recordMetric) {
                    if (outcome instanceof Outcome.Match) {
                        metrics.recordMatch(upstream.id(), elapsedMs);
                    } else if (errorReason != null) {
                        metrics.recordError(upstream.id(), errorReason, elapsedMs);
                    } else {
                        metrics.recordMiss(upstream.id(), elapsedMs);
                    }
                }
                if (recordSuccess) {
                    healthTracker.recordSuccess(upstream.id(), config.demoteAfterFailures());
                } else if (failureReason != null) {
                    healthTracker.recordFailure(
                        upstream.id(),
                        failureReason,
                        config.demoteAfterFailures(),
                        config.demoteCooldownMs()
                    );
                }

                if (finished != null) {
                    cancelAll(toCancel, timersToCancel);
                    future.complete(finished);
                } else if (shouldAdvance) {
                    advance.run();
                }
            }, httpExecutor);

            if (launched < upstreams.size()) {
                if (config.staggerMs() <= 0) {
                    if (advanced.compareAndSet(false, true)) {
                        launchNextLocked();
                    }
                } else {
                    timers.add(scheduler.schedule(advance, config.staggerMs(), TimeUnit.MILLISECONDS));
                }
            }
        }

        private void cancelAll(
            List<CompletableFuture<Outcome>> calls,
            List<ScheduledFuture<?>> scheduled
        ) {
            for (ScheduledFuture<?> t : scheduled) {
                t.cancel(false);
            }
            for (CompletableFuture<Outcome> c : calls) {
                c.cancel(true);
            }
        }
    }
}
