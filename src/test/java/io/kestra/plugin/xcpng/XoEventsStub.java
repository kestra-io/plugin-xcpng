package io.kestra.plugin.xcpng;

import io.kestra.plugin.xcpng.XoStubServer.Response;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The XO event stream on a {@link XoStubServer}: each {@code GET /events} gets a connection (conn-1, conn-2, ...) that
 * answers {@code init} with its id, accepts a subscription and is then fed by the test.
 */
public final class XoEventsStub {
    public final class Connection {
        private final String id;
        private final BlockingQueue<String> outbox = new LinkedBlockingQueue<>();
        private final AtomicBoolean dropped = new AtomicBoolean();
        private final AtomicBoolean clientGone = new AtomicBoolean();

        private Connection(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        public void send(String event, String data) {
            raw("event: " + event + "\ndata: " + data + "\n\n");
        }

        public void raw(String text) {
            outbox.add(text);
        }

        /** Ends the stream from XO's side. */
        public void drop() {
            dropped.set(true);
        }

        /** True once a write found the client gone: only seen while the stub writes a heartbeat. */
        public boolean clientGone() {
            return clientGone.get();
        }
    }

    private final XoStubServer stub;
    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    private final AtomicInteger counter = new AtomicInteger();
    private volatile boolean heartbeat;
    private volatile boolean withholdInit;
    private volatile Response subscribeResponse = Response.json(201, "{\"id\":\"VM\"}");

    private XoEventsStub(XoStubServer stub) {
        this.stub = stub;
    }

    public static XoEventsStub on(XoStubServer stub) {
        var events = new XoEventsStub(stub);
        stub.onStream("/events", events::serve);
        return events;
    }

    /** Writes an SSE comment every 100 ms, which keeps the stream alive and lets the stub notice a client that left. */
    public XoEventsStub heartbeat() {
        this.heartbeat = true;
        return this;
    }

    public XoEventsStub withholdInit() {
        this.withholdInit = true;
        return this;
    }

    public XoEventsStub subscribeReplies(Response response) {
        this.subscribeResponse = response;
        return this;
    }

    public List<Connection> connections() {
        return connections;
    }

    public Connection connection(int index, Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        while (connections.size() <= index) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("No connection #" + index + " to the event stream within " + timeout);
            }
            Thread.sleep(20);
        }
        return connections.get(index);
    }

    private void serve(XoStubServer.Request request, OutputStream out) throws IOException, InterruptedException {
        var connection = new Connection("conn-" + counter.incrementAndGet());
        stub.on("POST", "/events/" + connection.id + "/subscriptions", subscribeResponse);
        stub.on("DELETE", "/events/" + connection.id + "/subscriptions/VM", Response.noContent());
        connections.add(connection);

        if (!withholdInit) {
            write(out, "event: init\ndata: " + connection.id + "\n\n");
        }
        while (!connection.dropped.get()) {
            var text = connection.outbox.poll(100, TimeUnit.MILLISECONDS);
            try {
                if (text != null) {
                    write(out, text);
                } else if (heartbeat) {
                    write(out, ":\n");
                }
            } catch (IOException e) {
                connection.clientGone.set(true);
                throw e;
            }
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
