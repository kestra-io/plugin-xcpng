package io.kestra.plugin.xcpng;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.plugin.xcpng.task.AbortTask;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyStore;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class XoTlsTest {
    @Inject
    private RunContextFactory runContextFactory;

    private HttpsServer selfSignedServer() throws Exception {
        var keyStore = KeyStore.getInstance("PKCS12");
        try (var in = getClass().getResourceAsStream("/tls/stub.p12")) {
            keyStore.load(in, "changeit".toCharArray());
        }
        var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, "changeit".toCharArray());
        var context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);

        var server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/", exchange -> {
            // a plain read is AbortTask's pre-check (still running), a long-poll read its wait (aborted)
            var status = exchange.getRequestURI().getQuery() == null ? "pending" : "interrupted";
            var body = ("{\"id\":\"t1\",\"status\":\"" + status + "\"}").getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void trust_all_context_accepts_a_self_signed_certificate_with_a_wrong_host_name() throws Exception {
        var server = selfSignedServer();
        try {
            var client = HttpClient.newBuilder().sslContext(XoTls.trustAllContext()).build();
            var response = client.send(
                HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + server.getAddress().getPort() + "/")).build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(response.statusCode(), is(202));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void default_context_rejects_it_and_trust_all_is_not_installed_globally() throws Exception {
        var server = selfSignedServer();
        try {
            var client = HttpClient.newHttpClient();
            assertThrows(
                javax.net.ssl.SSLException.class,
                () -> client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + server.getAddress().getPort() + "/")).build(),
                    HttpResponse.BodyHandlers.ofString()
                )
            );
        } finally {
            server.stop(0);
        }
    }

    @Test
    void task_without_insecure_fails_with_a_hint_and_with_insecure_succeeds() throws Exception {
        var server = selfSignedServer();
        try {
            var url = "https://127.0.0.1:" + server.getAddress().getPort();
            var strict = AbortTask.builder().id("tls-strict").type(AbortTask.class.getName())
                .url(Property.ofValue(url)).token(Property.ofValue("t")).taskId(Property.ofValue("t1")).build();
            var e = assertThrows(IllegalStateException.class, () -> strict.run(runContextFactory.of(Map.of())));
            assertThat(e.getMessage(), containsString("insecure: true"));

            var relaxed = AbortTask.builder().id("tls-relaxed").type(AbortTask.class.getName())
                .url(Property.ofValue(url)).token(Property.ofValue("t")).taskId(Property.ofValue("t1")).insecure(Property.ofValue(true)).build();
            relaxed.run(runContextFactory.of(Map.of()));
        } finally {
            server.stop(0);
        }
    }

    // a proxy or an XO restarting behind it: the connection is accepted, then closed in the middle of the handshake
    private static ServerSocket handshakeClosingServer(AtomicInteger connections) throws IOException {
        var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.startVirtualThread(() -> {
            while (!server.isClosed()) {
                try (var socket = server.accept()) {
                    connections.incrementAndGet();
                    socket.getInputStream().read(new byte[4096]);
                } catch (IOException ignored) {
                    // the server was closed, or the client gave up
                }
            }
        });
        return server;
    }

    private static XoClient client(int port) {
        return XoClientFactory.create(new XoConnection("https://127.0.0.1:" + port + "/rest/v0", "t", null, null, false, Duration.ofSeconds(5), Duration.ofSeconds(5)));
    }

    @Test
    void a_connection_closed_during_the_handshake_is_retried_by_the_task_waiter() throws Exception {
        var connections = new AtomicInteger();
        try (var server = handshakeClosingServer(connections); var client = client(server.getLocalPort())) {
            var waiter = new XoTaskWaiter(client, NOPLogger.NOP_LOGGER, Duration.ofMillis(10), Duration.ofSeconds(1));

            var e = assertThrows(IllegalStateException.class, () -> waiter.awaitEnd("t1", Duration.ofMinutes(1)));

            assertThat(e.getMessage(), containsString("Gave up after PT1S"));
            assertThat(e.getMessage(), containsString("speaks TLS on this port"));
            assertThat(e.getMessage(), not(containsString("insecure")));
            assertThat(connections.get(), greaterThan(1));
        }
    }

    @Test
    void a_connection_closed_during_the_handshake_is_worth_a_retry_for_the_event_stream() throws Exception {
        try (var server = handshakeClosingServer(new AtomicInteger()); var client = client(server.getLocalPort())) {
            var e = assertThrows(IOException.class, () -> XoEventStream.open(client, "VM", List.of("id"), Duration.ofSeconds(30), NOPLogger.NOP_LOGGER));

            assertThat(e.getMessage(), containsString("speaks TLS on this port"));
        }
    }

    @Test
    void an_untrusted_certificate_fails_the_task_waiter_at_once() throws Exception {
        var server = selfSignedServer();
        try (var client = client(server.getAddress().getPort())) {
            var waiter = new XoTaskWaiter(client, NOPLogger.NOP_LOGGER);
            var start = System.nanoTime();

            var e = assertThrows(IllegalStateException.class, () -> waiter.awaitEnd("t1", Duration.ofMinutes(5)));

            assertThat(e.getMessage(), containsString("insecure: true"));
            assertThat(e.getMessage(), not(containsString("Gave up")));
            assertThat(Duration.ofNanos(System.nanoTime() - start).toSeconds(), lessThan(10L));
        } finally {
            server.stop(0);
        }
    }
}
