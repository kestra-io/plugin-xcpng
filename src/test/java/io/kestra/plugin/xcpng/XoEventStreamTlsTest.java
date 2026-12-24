package io.kestra.plugin.xcpng;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The event stream goes through the task's own HTTP client, so `insecure` must apply to it and to nothing else. */
class XoEventStreamTlsTest {
    private HttpsServer selfSignedEventServer() throws Exception {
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
        // the event stream handler holds its thread: the subscription must be served on another
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            var path = exchange.getRequestURI().getPath();
            exchange.getRequestBody().readAllBytes();
            if (path.endsWith("/events")) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write("event: init\ndata: conn-1\n\n".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                try {
                    Thread.sleep(Duration.ofSeconds(5));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            } else if (exchange.getRequestMethod().equals("POST")) {
                var body = "{\"id\":\"VM\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(201, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(204, -1);
            }
            exchange.close();
        });
        server.start();
        return server;
    }

    private static XoClient client(HttpsServer server, boolean insecure) {
        return XoClientFactory.create(new XoConnection("https://127.0.0.1:" + server.getAddress().getPort() + "/rest/v0", "t", null, null, insecure, Duration.ofSeconds(5), Duration.ofSeconds(5)));
    }

    @Test
    void a_self_signed_certificate_is_refused_with_a_hint_unless_insecure_is_set() throws Exception {
        var server = selfSignedEventServer();
        try {
            try (var strict = client(server, false)) {
                var e = assertThrows(IllegalStateException.class, () -> XoEventStream.open(strict, "VM", List.of("id"), Duration.ofSeconds(30), NOPLogger.NOP_LOGGER));

                assertThat(e.getMessage(), containsString("insecure: true"));
            }

            try (var relaxed = client(server, true); var stream = XoEventStream.open(relaxed, "VM", List.of("id"), Duration.ofSeconds(30), NOPLogger.NOP_LOGGER)) {
                assertThat(stream.next(Duration.ofMillis(200)) == null, is(true));
            }
        } finally {
            server.stop(0);
        }
    }
}
