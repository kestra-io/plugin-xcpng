package io.kestra.plugin.xcpng;

import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.jupiter.api.Assertions.assertThrows;

class XoTaskWaiterRetryTest extends AbstractXoStubTest {
    private static XoClient client(String url) {
        return XoClientFactory.create(new XoConnection(url + "/rest/v0", "t", null, null, false, Duration.ofSeconds(2), Duration.ofSeconds(5)));
    }

    private static XoTaskWaiter waiter(String url) {
        return new XoTaskWaiter(client(url), LoggerFactory.getLogger(XoTaskWaiterRetryTest.class), Duration.ofMillis(10));
    }

    @Test
    void an_unreachable_server_fails_long_before_the_wait_timeout() {
        var start = System.nanoTime();

        var e = assertThrows(IllegalStateException.class, () -> waiter("http://127.0.0.1:1").await("t1", Duration.ofMinutes(5)));

        assertThat(e.getMessage(), containsString("cannot reach the server"));
        assertThat(Duration.ofNanos(System.nanoTime() - start).toSeconds(), lessThan(30L));
    }

    @Test
    void a_failed_poll_after_a_kill_is_reported_as_killed_without_a_connection_retry_warning() {
        var logs = new CopyOnWriteArrayList<String>();
        var waiter = new XoTaskWaiter(client("http://127.0.0.1:1"), recordingLogger(logs), () -> true);

        var e = assertThrows(IllegalStateException.class, () -> waiter.awaitEnd("t1", Duration.ofMinutes(5)));

        assertThat(e.getMessage(), containsString("Killed: stopped waiting"));
        assertThat(logs, empty());
    }

    @Test
    void a_single_connection_failure_is_retried() throws Exception {
        var calls = new AtomicInteger();
        stub.on("GET", "/tasks/t1", request -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("simulated connection drop");
            }
            return Response.json(200, taskJson("t1", "success", "{}"));
        });

        var result = waiter(stub.url()).await("t1", Duration.ofSeconds(30));

        assertThat(result.status(), is("success"));
        assertThat(calls.get(), is(2));
    }

    @Test
    void the_long_poll_timeout_is_per_request_and_leaves_the_client_read_timeout_alone() throws Exception {
        stub.on("GET", "/tasks/t1", request -> {
            try {
                Thread.sleep(Duration.ofSeconds(8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Response.json(200, taskJson("t1", "pending", "null"));
        });
        var client = client(stub.url());
        var start = System.nanoTime();

        assertThrows(XoTaskWaiter.TimeoutException.class, () -> new XoTaskWaiter(client, LoggerFactory.getLogger(XoTaskWaiterRetryTest.class), Duration.ofMillis(10)).awaitEnd("t1", Duration.ofSeconds(1)));

        // the 5 s client read timeout would have let the poll run longer than the 1 s wait budget
        assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis(), lessThan(4000L));
        assertThat(client.apiClient().getReadTimeout(), is(Duration.ofSeconds(5)));
    }
}
