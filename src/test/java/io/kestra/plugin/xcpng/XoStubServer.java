package io.kestra.plugin.xcpng;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * In-process stand-in for Xen Orchestra, for what the xo-api-sim simulator does not cover
 * (task waiting, abort, Location headers, failures).
 */
public final class XoStubServer implements AutoCloseable {
    public record Request(String method, String path, String query, Map<String, List<String>> headers, String body) {
        public String header(String name) {
            return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(entry -> entry.getValue().getFirst())
                .findFirst()
                .orElse(null);
        }
    }

    public record Response(int status, String body, Map<String, String> headers) {
        public static Response json(int status, String body) {
            return new Response(status, body, Map.of("Content-Type", "application/json"));
        }

        public static Response accepted(String taskId) {
            return new Response(
                202,
                "{\"taskId\":\"" + taskId + "\"}",
                Map.of("Content-Type", "application/json", "Location", "/rest/v0/tasks/" + taskId)
            );
        }

        public static Response noContent() {
            return new Response(204, "", Map.of());
        }
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private final Map<String, Function<Request, Response>> routes = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    private XoStubServer(HttpServer server, ExecutorService executor) {
        this.server = server;
        this.executor = executor;
    }

    public static XoStubServer start() throws IOException {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        // a handler that blocks (an XO that never answers) must not stall the other requests
        var executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        var stub = new XoStubServer(server, executor);
        server.createContext("/", stub::handle);
        server.start();
        return stub;
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public XoStubServer on(String method, String path, Function<Request, Response> handler) {
        routes.put(method + " /rest/v0" + path, handler);
        return this;
    }

    public XoStubServer on(String method, String path, Response response) {
        return on(method, path, request -> response);
    }

    public List<Request> requests() {
        return requests;
    }

    public List<Request> requests(String method, String path) {
        return requests.stream().filter(r -> r.method().equals(method) && r.path().equals("/rest/v0" + path)).toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        var request = new Request(
            exchange.getRequestMethod(),
            exchange.getRequestURI().getPath(),
            exchange.getRequestURI().getRawQuery(),
            Map.copyOf(exchange.getRequestHeaders()),
            body
        );
        requests.add(request);

        var handler = routes.get(request.method() + " " + request.path());
        var response = handler == null
            ? Response.json(404, "{\"error\":\"not stubbed: " + request.method() + " " + request.path() + "\"}")
            : handler.apply(request);

        response.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        var bytes = response.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(response.status(), response.status() == 204 ? -1 : bytes.length);
        if (response.status() != 204) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
