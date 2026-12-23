package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.kestra.core.serializers.JacksonMapper;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.ApiException;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One connection to the XO event stream ({@code GET /events}) with one subscription on it. The SDK cannot stream
 * (its {@code openSseConnection()} returns {@code void}), so the stream is read over the SDK client's own HTTP client,
 * which carries the task's TLS context and authentication.
 *
 * <p>A reader thread only parses lines into a bounded queue, so that XO, which cuts a client that falls behind, never
 * waits on the work done for an event. When the queue is full the event is dropped and the caller is told to resync
 * with an {@link #OVERFLOW} event. Failures that a reconnect can fix are {@link IOException}s: the caller is expected to
 * back off and open a new stream. A failure that would repeat (refused credentials, a missing endpoint, a redirect, an
 * answer that is not an event stream, a refused subscription, a certificate error) is an {@link IllegalStateException}.
 */
public final class XoEventStream implements AutoCloseable {
    /** {@code receivedAt} is the {@link System#nanoTime()} at which the event was read off the stream. */
    public record Event(String name, String data, long receivedAt) {
        public Event(String name, String data) {
            this(name, data, 0);
        }
    }

    /** Not sent by XO: returned by {@link #next} once events were dropped because the consumer was too slow. */
    public static final String OVERFLOW = "overflow";

    static final int QUEUE_CAPACITY = 10_000;
    // queued when the reader ends, so that a consumer blocked in next() wakes at once
    private static final Event END = new Event("end", "");
    static final String READER_THREAD = "xcpng-events-reader";
    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration UNSUBSCRIBE_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READER_JOIN = Duration.ofSeconds(2);
    private static final int MAX_ERROR_BODY = 2000;

    private final XoClient client;
    private final Duration pingTimeout;
    private final Logger logger;
    private final BlockingQueue<Event> queue;
    private final InputStream body;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean overflowed = new AtomicBoolean();
    private volatile boolean ended;
    private volatile Throwable endCause;
    private volatile long lastActivity = System.nanoTime();
    private Thread reader;
    private String connectionId;
    private String subscriptionId;

    private XoEventStream(XoClient client, Duration pingTimeout, Logger logger, int capacity, InputStream body) {
        this.client = client;
        this.pingTimeout = pingTimeout;
        this.logger = logger;
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.body = body;
    }

    /**
     * Opens the stream, reads XO's {@code init} event for the connection id and subscribes to {@code collection}
     * with the given {@code fields}. The returned stream is ready: events of the collection are being queued.
     */
    public static XoEventStream open(XoClient client, String collection, List<String> fields, Duration pingTimeout, Logger logger) throws IOException {
        return open(client, collection, fields, pingTimeout, logger, QUEUE_CAPACITY);
    }

    static XoEventStream open(XoClient client, String collection, List<String> fields, Duration pingTimeout, Logger logger, int capacity) throws IOException {
        return open(client, collection, fields, pingTimeout, logger, capacity, HANDSHAKE_TIMEOUT);
    }

    // only tests shorten the handshake timeout
    static XoEventStream open(
        XoClient client, String collection, List<String> fields, Duration pingTimeout, Logger logger, int capacity, Duration handshakeTimeout
    ) throws IOException {
        var stream = new XoEventStream(client, pingTimeout, logger, capacity, connect(client, handshakeTimeout));
        try {
            stream.start(handshakeTimeout);
            stream.subscribe(collection, fields);
        } catch (IOException | RuntimeException e) {
            stream.close();
            throw e;
        }
        return stream;
    }

    private static InputStream connect(XoClient client, Duration handshakeTimeout) throws IOException {
        var apiClient = client.apiClient();
        var request = HttpRequest.newBuilder(URI.create(apiClient.getBaseUri() + "/events"))
            .header("Accept", "text/event-stream")
            .GET();
        apiClient.getRequestInterceptor().accept(request);

        // no request timeout: from Java 26 on it also covers the body (JDK-8208693), which never ends here
        var pending = apiClient.getHttpClient().sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response;
        try {
            response = pending.get(handshakeTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            abandon(pending);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while opening the Xen Orchestra event stream");
        } catch (TimeoutException e) {
            abandon(pending);
            var timeout = new HttpTimeoutException("no response within " + handshakeTimeout);
            throw failure("open /events", new ApiException(timeout), false);
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case RuntimeException cause -> throw cause;
                case Error cause -> throw cause;
                case Throwable cause -> throw failure("open /events", new ApiException(cause), false);
            }
        }

        if (response.statusCode() != 200) {
            var errorBody = errorBody(response.body(), handshakeTimeout);
            throw failure("open /events", new ApiException(response.statusCode(), "", response.headers(), errorBody), false);
        }
        var contentType = response.headers().firstValue("Content-Type").orElse("");
        if (!contentType.strip().toLowerCase(Locale.ROOT).startsWith("text/event-stream")) {
            try (var in = response.body()) {
                throw new IllegalStateException("Xen Orchestra call 'open /events' answered HTTP 200 with '" + StringUtils.defaultIfBlank(contentType, "no Content-Type")
                    + "' instead of an event stream (text/event-stream). Check that the 'url' (scheme and host) points at Xen Orchestra and not at a proxy or login page.");
            }
        }
        return response.body();
    }

    // a response that came in spite of the cancel would keep its connection open
    private static void abandon(CompletableFuture<HttpResponse<InputStream>> pending) {
        if (!pending.cancel(true)) {
            pending.thenAccept(response -> close(response.body()));
        }
    }

    // nothing else bounds this read: closing the body ends it when XO does not finish its error
    private static String errorBody(InputStream body, Duration timeout) {
        var watchdog = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(timeout);
                close(body);
            } catch (InterruptedException ignored) {
                // the body was read in time
            }
        });
        try (body) {
            return new String(body.readNBytes(MAX_ERROR_BODY), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        } finally {
            watchdog.interrupt();
        }
    }

    private static void close(InputStream body) {
        try {
            body.close();
        } catch (IOException ignored) {
            // nothing left to release
        }
    }

    private void start(Duration handshakeTimeout) throws IOException {
        reader = Thread.ofPlatform().daemon().name(READER_THREAD).start(this::read);

        var deadline = System.nanoTime() + handshakeTimeout.toNanos();
        while (connectionId == null) {
            var left = deadline - System.nanoTime();
            if (left <= 0) {
                throw new IOException("Xen Orchestra did not send its 'init' event within " + handshakeTimeout.toSeconds() + " s: check that the 'url' points at Xen Orchestra and that no proxy buffers the stream");
            }
            var ended = this.ended;
            try {
                var event = queue.poll(Math.min(left, TimeUnit.MILLISECONDS.toNanos(200)), TimeUnit.NANOSECONDS);
                if (event != null && "init".equals(event.name())) {
                    connectionId = connectionId(event.data());
                } else if (event == null && ended) {
                    throw new IOException("The event stream ended before XO sent its 'init' event" + causeSuffix());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while waiting for the Xen Orchestra 'init' event");
            }
        }
    }

    static String connectionId(String data) {
        var text = data.strip();
        if (text.startsWith("\"") || text.startsWith("{")) {
            try {
                var json = JacksonMapper.ofJson().readTree(text);
                var id = json.isObject() ? json.path("id") : json;
                if (id.isTextual() && !id.asText().isBlank()) {
                    return id.asText();
                }
            } catch (JsonProcessingException e) {
                // not JSON after all: the raw text is the id
            }
        }
        return text;
    }

    private void subscribe(String collection, List<String> fields) throws IOException {
        var action = "subscribe to " + collection + " events";
        try {
            var reply = XoActions.checked(XoActions.send(client, "POST", "/events/" + ApiClient.urlEncode(connectionId) + "/subscriptions", Map.of("collection", collection, "fields", fields)));
            var id = XoActions.parse(client, reply.body()).path("id");
            subscriptionId = id.isTextual() && !id.asText().isBlank() ? id.asText() : collection;
        } catch (ApiException e) {
            // the connection id is already gone: a new stream gets a new one
            if (e.getCode() == 404) {
                throw new IOException(XoErrors.translate(action, e).getMessage(), e);
            }
            throw failure(action, e, false);
        }
    }

    private void read() {
        try (var lines = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            SseParser.parse(lines, () -> lastActivity = System.nanoTime(), this::dispatch);
            endCause = new EOFException("Xen Orchestra closed the event stream");
        } catch (IOException e) {
            endCause = e;
        } finally {
            ended = true;
            queue.offer(END);
        }
    }

    private void dispatch(Event event) {
        var stamped = new Event(event.name(), event.data(), System.nanoTime());
        switch (event.name()) {
            case "init", "add", "update", "remove" -> {
                if (!queue.offer(stamped)) {
                    overflowed.set(true);
                }
            }
            case "ping" -> {
                // only proves the connection is alive, which every line already did
            }
            default -> logger.debug("Ignoring a '{}' event of the Xen Orchestra event stream", event.name());
        }
    }

    /**
     * The next event, or {@code null} when none came within {@code wait}.
     *
     * @throws IOException when the stream ended, or XO sent nothing at all (not even a ping) for longer than the ping timeout
     */
    public Event next(Duration wait) throws IOException, InterruptedException {
        // read before polling: an end seen here means every event it follows is already queued
        var wasEnded = ended;
        var event = queue.poll(wait.toNanos(), TimeUnit.NANOSECONDS);
        if (event != null && event != END) {
            return event;
        }
        if (overflowed.compareAndSet(true, false)) {
            return new Event(OVERFLOW, "");
        }
        if (wasEnded || event == END) {
            throw new IOException("The Xen Orchestra event stream ended" + causeSuffix(), endCause);
        }
        var silent = Duration.ofNanos(System.nanoTime() - lastActivity);
        if (silent.compareTo(pingTimeout) > 0) {
            throw new IOException("Xen Orchestra sent nothing, not even a ping, for " + silent.toSeconds() + " s (ping timeout " + pingTimeout + "): the connection is considered dead");
        }
        return null;
    }

    private String causeSuffix() {
        var cause = endCause;
        return cause == null || cause.getMessage() == null ? "" : ": " + cause.getMessage();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // a dead connection cannot answer: do not wait on it
        if (subscriptionId != null && !ended && Duration.ofNanos(System.nanoTime() - lastActivity).compareTo(pingTimeout) <= 0) {
            unsubscribe();
        }
        try {
            body.close();
        } catch (IOException e) {
            logger.debug("Error while closing the Xen Orchestra event stream: {}", e.getMessage());
        }
        joinReader();
    }

    private void unsubscribe() {
        try {
            XoActions.send(client, "DELETE", "/events/" + ApiClient.urlEncode(connectionId) + "/subscriptions/" + ApiClient.urlEncode(subscriptionId), null, UNSUBSCRIBE_TIMEOUT);
        } catch (ApiException e) {
            logger.debug("Could not remove the Xen Orchestra event subscription: {}", e.getMessage());
        }
    }

    private void joinReader() {
        if (reader == null) {
            return;
        }
        try {
            if (!reader.join(READER_JOIN)) {
                reader.interrupt();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Turns a failed call into what the caller should throw: an {@link IOException} when a retry can succeed, and a thrown
     * {@link IllegalStateException} (XO's own message and hint) when it cannot.
     */
    public static IOException failure(String action, ApiException e, boolean filtered) {
        var translated = XoErrors.translate(action, e, filtered);
        if (isFatal(e)) {
            throw translated;
        }
        return new IOException(translated.getMessage(), e);
    }

    // redirects (not followed) and client errors repeat (401, 403, 404 on an old XO, 400...), except a request timeout and a throttling; so do a
    // 501 (the endpoint is not implemented) and a certificate failure
    private static boolean isFatal(ApiException e) {
        var code = e.getCode();
        if (code == 0) {
            return XoErrors.isCertificateFailure(e);
        }
        return code == 501 || code >= 300 && code < 500 && code != 408 && code != 429;
    }
}
