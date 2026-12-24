package io.kestra.plugin.xcpng;

import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class XoEventStreamTest extends AbstractXoStubTest {
    private static final List<String> FIELDS = List.of("id", "name_label");
    private static final Duration SHORT = Duration.ofMillis(300);

    private XoEventsStub events;

    private XoClient client() {
        return XoClientFactory.create(new XoConnection(stub.url() + "/rest/v0", TOKEN, null, null, false, Duration.ofSeconds(5), Duration.ofSeconds(5)));
    }

    private XoEventStream open(XoClient client, Duration pingTimeout) throws IOException {
        return XoEventStream.open(client, "VM", FIELDS, pingTimeout, NOPLogger.NOP_LOGGER);
    }

    private static boolean readerAlive() {
        return Thread.getAllStackTraces().keySet().stream().anyMatch(thread -> thread.getName().equals(XoEventStream.READER_THREAD) && thread.isAlive());
    }

    @Test
    void the_handshake_reads_the_connection_id_and_subscribes_with_the_collection_and_fields() throws Exception {
        events = XoEventsStub.on(stub);

        try (var client = client(); var stream = open(client, Duration.ofSeconds(30))) {
            var open = stub.requests("GET", "/events").getFirst();
            assertThat(open.header("Accept"), is("text/event-stream"));
            assertThat(open.header("Cookie"), containsString("authenticationToken=" + TOKEN));

            var subscription = stub.requests("POST", "/events/conn-1/subscriptions");
            assertThat(subscription, hasSize(1));
            assertThat(JacksonMapper.toMap(subscription.getFirst().body()), is(Map.of("collection", "VM", "fields", List.of("id", "name_label"))));
            assertThat(subscription.getFirst().header("Cookie"), containsString("authenticationToken=" + TOKEN));
        }
    }

    @Test
    void events_come_out_in_order_and_pings_are_swallowed() throws Exception {
        events = XoEventsStub.on(stub);

        try (var client = client(); var stream = open(client, Duration.ofSeconds(30))) {
            var connection = events.connection(0, Duration.ofSeconds(5));
            connection.send("ping", "1700000000");
            connection.send("add", "{\"id\":\"vm-1\"}");
            connection.send("update", "{\"id\":\"vm-1\"}");
            connection.send("remove", "{\"id\":\"vm-1\"}");

            assertThat(stream.next(Duration.ofSeconds(5)).name(), is("add"));
            assertThat(stream.next(Duration.ofSeconds(5)).name(), is("update"));
            var removed = stream.next(Duration.ofSeconds(5));
            assertThat(removed.name(), is("remove"));
            assertThat(removed.data(), is("{\"id\":\"vm-1\"}"));
            assertThat(stream.next(SHORT), nullValue());
        }
    }

    @Test
    void a_json_connection_id_is_accepted() {
        assertThat(XoEventStream.connectionId("\"conn-9\""), is("conn-9"));
        assertThat(XoEventStream.connectionId("{\"id\":\"conn-9\"}"), is("conn-9"));
        assertThat(XoEventStream.connectionId("conn-9\n"), is("conn-9"));
    }

    @Test
    void a_stream_that_goes_quiet_for_the_ping_timeout_is_reported_dead() throws Exception {
        events = XoEventsStub.on(stub);

        try (var client = client(); var stream = open(client, Duration.ofMillis(600))) {
            assertThat(stream.next(SHORT), nullValue());
            Thread.sleep(700);

            var e = assertThrows(IOException.class, () -> stream.next(SHORT));

            assertThat(e.getMessage(), containsString("not even a ping"));
        }
        // a connection that stopped answering is not asked to unsubscribe
        assertThat(stub.requests("DELETE", "/events/conn-1/subscriptions/VM"), hasSize(0));
    }

    @Test
    void any_line_keeps_the_connection_alive_even_a_comment() throws Exception {
        events = XoEventsStub.on(stub).heartbeat();

        try (var client = client(); var stream = open(client, Duration.ofMillis(600))) {
            for (var i = 0; i < 8; i++) {
                assertThat(stream.next(Duration.ofMillis(150)), nullValue());
            }
        }
    }

    @Test
    void a_stream_closed_by_xo_is_reported_after_the_events_that_preceded_it() throws Exception {
        events = XoEventsStub.on(stub);

        try (var client = client(); var stream = open(client, Duration.ofSeconds(30))) {
            var connection = events.connection(0, Duration.ofSeconds(5));
            connection.send("add", "{\"id\":\"vm-1\"}");
            connection.drop();

            assertThat(stream.next(Duration.ofSeconds(5)).name(), is("add"));
            var e = assertThrows(IOException.class, () -> {
                while (true) {
                    stream.next(Duration.ofSeconds(5));
                }
            });
            assertThat(e.getMessage(), containsString("event stream ended"));
        }
    }

    @Test
    void events_that_arrive_faster_than_they_are_read_are_dropped_and_signalled_once() throws Exception {
        events = XoEventsStub.on(stub);

        try (var client = client(); var stream = XoEventStream.open(client, "VM", FIELDS, Duration.ofSeconds(30), NOPLogger.NOP_LOGGER, 2)) {
            var connection = events.connection(0, Duration.ofSeconds(5));
            for (var i = 0; i < 10; i++) {
                connection.send("update", "{\"id\":\"vm-" + i + "\"}");
            }
            Eventually.await("the stub to have written every event", () -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return true;
            });

            assertThat(stream.next(SHORT).data(), is("{\"id\":\"vm-0\"}"));
            assertThat(stream.next(SHORT).data(), is("{\"id\":\"vm-1\"}"));
            assertThat(stream.next(SHORT).name(), is(XoEventStream.OVERFLOW));
            assertThat(stream.next(SHORT), nullValue());
        }
    }

    @Test
    void closing_unsubscribes_closes_the_connection_and_stops_the_reader_thread() throws Exception {
        events = XoEventsStub.on(stub).heartbeat();
        var client = client();
        var stream = open(client, Duration.ofSeconds(30));
        var connection = events.connection(0, Duration.ofSeconds(5));
        assertThat(readerAlive(), is(true));

        stream.close();
        client.close();

        assertThat(stub.requests("DELETE", "/events/conn-1/subscriptions/VM"), hasSize(1));
        Eventually.await("the stub to notice that the client left", connection::clientGone);
        Eventually.await("the reader thread to end", () -> !readerAlive());
    }

    @Test
    void closing_twice_is_harmless() throws Exception {
        events = XoEventsStub.on(stub);
        var client = client();
        var stream = open(client, Duration.ofSeconds(30));

        stream.close();
        stream.close();
        client.close();

        assertThat(stub.requests("DELETE", "/events/conn-1/subscriptions/VM"), hasSize(1));
    }

    /** A raw server that reads the request, writes {@code reply} and then nothing: {@code closed} tells that the client hung up. */
    private static final class SilentServer implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        private final CountDownLatch requested = new CountDownLatch(1);
        private final CountDownLatch closed = new CountDownLatch(1);

        private SilentServer(String reply) throws IOException {
            Thread.ofPlatform().daemon().start(() -> {
                try (var socket = server.accept()) {
                    var in = socket.getInputStream();
                    var request = new StringBuilder();
                    for (int read = in.read(); read >= 0 && !request.append((char) read).toString().endsWith("\r\n\r\n"); read = in.read()) {
                        // up to the end of the request headers
                    }
                    requested.countDown();
                    socket.getOutputStream().write(reply.getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    try {
                        while (in.read() >= 0) {
                            // nothing more is expected
                        }
                    } catch (IOException reset) {
                        // a reset is a hang-up too
                    }
                    closed.countDown();
                } catch (IOException ignored) {
                    // the test is over
                }
            });
        }

        private XoClient client() {
            return XoClientFactory.create(new XoConnection(
                "http://127.0.0.1:" + server.getLocalPort() + "/rest/v0", TOKEN, null, null, false, Duration.ofSeconds(5), Duration.ofSeconds(5)
            ));
        }

        private XoEventStream open(XoClient client, Duration handshakeTimeout) throws IOException {
            return XoEventStream.open(client, "VM", FIELDS, Duration.ofSeconds(30), NOPLogger.NOP_LOGGER, 10, handshakeTimeout);
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    @Test
    void a_server_that_never_sends_headers_is_given_up_and_disconnected() throws Exception {
        try (var server = new SilentServer(""); var client = server.client()) {
            var e = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(IOException.class, () -> server.open(client, SHORT)));

            assertThat(e.getMessage(), containsString("open /events"));
            assertThat(e.getMessage(), containsString("no response within PT0.3S"));
            assertThat(server.closed.await(5, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    void an_interrupt_while_waiting_for_the_headers_ends_the_handshake() throws Exception {
        try (var server = new SilentServer(""); var client = server.client()) {
            var failure = new AtomicReference<Throwable>();
            var interrupted = new AtomicBoolean();
            var thread = Thread.ofPlatform().start(() -> {
                try {
                    server.open(client, Duration.ofSeconds(30)).close();
                } catch (IOException e) {
                    failure.set(e);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            assertThat(server.requested.await(5, TimeUnit.SECONDS), is(true));

            thread.interrupt();

            assertThat(thread.join(Duration.ofSeconds(10)), is(true));
            assertThat(failure.get(), instanceOf(InterruptedIOException.class));
            assertThat(interrupted.get(), is(true));
            assertThat(server.closed.await(5, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    void an_error_body_that_never_ends_does_not_hold_the_handshake() throws Exception {
        try (var server = new SilentServer("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 100\r\n\r\npartial"); var client = server.client()) {
            var e = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(IOException.class, () -> server.open(client, Duration.ofSeconds(1))));

            assertThat(e.getMessage(), containsString("HTTP 503"));
        }
    }

    @Test
    void a_refused_connection_on_open_is_worth_a_retry() throws Exception {
        var server = new SilentServer("");
        server.close();

        try (var client = server.client()) {
            var e = assertThrows(IOException.class, () -> server.open(client, Duration.ofSeconds(5)));

            assertThat(e.getMessage(), containsString("cannot reach the server"));
        }
    }

    @Test
    void refused_credentials_are_a_fatal_error_with_the_rbac_hint() {
        stub.on("GET", "/events", Response.json(403, "{\"error\":\"forbidden\"}"));

        try (var client = client()) {
            var e = assertThrows(IllegalStateException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("HTTP 403"));
            assertThat(e.getMessage(), containsString("ACLs"));
        }
    }

    @Test
    void a_missing_events_endpoint_names_the_minimum_xen_orchestra_version() {
        stub.on("GET", "/events", Response.json(404, "{\"error\":\"not found\"}"));

        try (var client = client()) {
            var e = assertThrows(IllegalStateException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("HTTP 404"));
            assertThat(e.getMessage(), containsString("6.11.0"));
        }
    }

    @Test
    void a_redirect_is_fatal_and_points_at_the_url() {
        stub.on("GET", "/events", new Response(301, "", Map.of("Location", "https://xo.example.org/rest/v0/events?token=secret")));

        try (var client = client()) {
            var e = assertThrows(IllegalStateException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("HTTP 301"));
            assertThat(e.getMessage(), containsString("check the 'url' (scheme and host)"));
            assertThat(e.getMessage(), containsString("https://xo.example.org/rest/v0/events."));
            assertThat(e.getMessage(), not(containsString("secret")));
        }
    }

    @Test
    void a_200_that_is_not_an_event_stream_is_fatal() {
        stub.on("GET", "/events", new Response(200, "<html>login</html>", Map.of("Content-Type", "text/html")));

        try (var client = client()) {
            var e = assertThrows(IllegalStateException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("text/html"));
            assertThat(e.getMessage(), containsString("Check that the 'url'"));
        }
    }

    @Test
    void a_server_error_on_open_is_worth_a_retry() {
        stub.on("GET", "/events", Response.json(503, "{\"error\":\"starting\"}"));

        try (var client = client()) {
            var e = assertThrows(IOException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("HTTP 503"));
        }
    }

    @Test
    void a_501_on_open_is_fatal_and_says_the_endpoint_is_not_implemented() {
        stub.on("GET", "/events", Response.json(501, "{\"error\":\"not implemented\"}"));

        try (var client = client()) {
            var e = assertThrows(IllegalStateException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("HTTP 501"));
            assertThat(e.getMessage(), containsString("does not implement this endpoint"));
        }
    }

    @Test
    void a_refused_subscription_is_fatal_and_leaves_nothing_open() throws Exception {
        events = XoEventsStub.on(stub).subscribeReplies(Response.json(403, "{\"error\":\"no read access\"}")).heartbeat();
        var failed = new AtomicBoolean();

        try (var client = client()) {
            var e = assertThrows(IllegalStateException.class, () -> open(client, Duration.ofSeconds(30)));
            failed.set(true);

            assertThat(e.getMessage(), containsString("subscribe to VM events"));
            assertThat(e.getMessage(), containsString("HTTP 403"));
        }
        assertThat(failed.get(), is(true));
        Eventually.await("the reader thread to end", () -> !readerAlive());
        assertThat(stub.requests("DELETE", "/events/conn-1/subscriptions/VM"), hasSize(0));
    }

    @Test
    void a_subscription_that_lost_its_connection_is_worth_a_retry() {
        events = XoEventsStub.on(stub).subscribeReplies(Response.json(404, "{\"error\":\"no such connection\"}"));

        try (var client = client()) {
            var e = assertThrows(IOException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("HTTP 404"));
        }
    }

    @Test
    void no_init_event_means_the_stream_is_not_xo_s() {
        events = XoEventsStub.on(stub).withholdInit();
        var ended = new AtomicBoolean();

        try (var client = client()) {
            // the handshake wait is 30 s: end the stream from XO's side instead of waiting for it
            Thread.startVirtualThread(() -> {
                try {
                    events.connection(0, Duration.ofSeconds(5)).drop();
                    ended.set(true);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });

            var e = assertThrows(IOException.class, () -> open(client, Duration.ofSeconds(30)));

            assertThat(e.getMessage(), containsString("before XO sent its 'init' event"));
            assertThat(e.getMessage(), not(containsString("null")));
        }
        assertThat(ended.get(), is(true));
    }
}
