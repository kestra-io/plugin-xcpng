package io.kestra.plugin.xcpng;

import io.kestra.plugin.xcpng.XoStubServer.Response;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class XoTaskWaiterRetryTest extends AbstractXoStubTest {
    private static XoClient client(String url) {
        return XoClientFactory.create(new XoConnection(url + "/rest/v0", "t", null, null, false, Duration.ofSeconds(2), Duration.ofSeconds(5)));
    }

    private static XoTaskWaiter waiter(String url) {
        return new XoTaskWaiter(client(url), LoggerFactory.getLogger(XoTaskWaiterRetryTest.class), Duration.ofMillis(10));
    }

    private XoTaskWaiter shortOutageWaiter(String url, List<String> logs, Duration tolerance) {
        return new XoTaskWaiter(client(url), recordingLogger(logs), Duration.ofMillis(10), tolerance);
    }

    @Test
    void an_unreachable_server_fails_once_the_outage_tolerance_is_spent() {
        var start = System.nanoTime();
        var logs = new CopyOnWriteArrayList<String>();

        var e = assertThrows(IllegalStateException.class, () -> shortOutageWaiter("http://127.0.0.1:1", logs, Duration.ofSeconds(1)).await("t1", Duration.ofMinutes(5)));

        assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis(), greaterThanOrEqualTo(1000L));
        assertThat(e.getMessage(), containsString("may still be running on XO"));
        assertThat(logs.stream().filter(line -> line.startsWith("warn: ")).toList(), hasSize(1));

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
    void gateway_errors_are_retried_until_xo_answers_again() throws Exception {
        var calls = new AtomicInteger();
        var logs = new CopyOnWriteArrayList<String>();
        stub.on("GET", "/tasks/t1", request -> switch (calls.incrementAndGet()) {
            case 1 -> Response.json(502, "{}");
            case 2 -> Response.json(503, "{}");
            case 3, 4, 5, 6 -> Response.json(504, "{}");
            default -> Response.json(200, taskJson("t1", "success", "{}"));
        });

        var result = shortOutageWaiter(stub.url(), logs, Duration.ofSeconds(30)).await("t1", Duration.ofSeconds(60));

        assertThat(result.status(), is("success"));
        assertThat(calls.get(), is(7));
        assertThat(logs.stream().filter(line -> line.startsWith("warn: ")).toList(), hasSize(1));
        assertThat(logs.stream().anyMatch(line -> line.contains("answers again")), is(true));
    }

    @Test
    void a_poll_that_gets_through_resets_the_outage_tolerance() throws Exception {
        var calls = new AtomicInteger();
        var logs = new CopyOnWriteArrayList<String>();
        // two outages of about 0.3 s, further apart than the 1 s tolerance: it fails unless the polls in between reset it
        stub.on("GET", "/tasks/t1", request -> {
            var call = calls.incrementAndGet();
            if (call <= 5 || call > 120 && call <= 125) {
                return Response.json(503, "{}");
            }
            return Response.json(200, taskJson("t1", call <= 125 ? "pending" : "success", "{}"));
        });
        var waiter = new XoTaskWaiter(client(stub.url()), recordingLogger(logs), Duration.ofMillis(10), Duration.ofSeconds(1));

        var start = System.nanoTime();
        var result = waiter.await("t1", Duration.ofSeconds(60));

        assertThat(result.status(), is("success"));
        assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis(), greaterThanOrEqualTo(1000L));
        assertThat(logs.stream().filter(line -> line.startsWith("warn: ")).toList(), hasSize(2));
    }

    @Test
    void other_server_errors_fail_at_once() {
        var calls = new AtomicInteger();
        stub.on("GET", "/tasks/t1", request -> {
            calls.incrementAndGet();
            return Response.json(500, "{}");
        });

        var e = assertThrows(IllegalStateException.class, () -> waiter(stub.url()).await("t1", Duration.ofSeconds(30)));

        assertThat(e.getMessage(), containsString("HTTP 500"));
        assertThat(calls.get(), is(1));
    }

    @Test
    void the_wait_timeout_wins_over_the_outage_tolerance() {
        stub.on("GET", "/tasks/t1", Response.json(503, "{}"));
        var start = System.nanoTime();

        var e = assertThrows(XoTaskWaiter.TimeoutException.class, () -> waiter(stub.url()).await("t1", Duration.ofSeconds(1)));

        assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis(), lessThan(4000L));
        assertThat(e.isUnreachable(), is(true));
        assertThat(e.getMessage(), containsString("HTTP 503"));
        assertThat(e.getMessage(), containsString("may still be running"));
    }

    @Test
    void a_kill_during_a_long_retry_pause_is_noticed_at_once() throws Exception {
        stub.on("GET", "/tasks/t1", Response.json(503, "{}"));
        var killed = new AtomicBoolean();
        var waiter = new XoTaskWaiter(client(stub.url()), LoggerFactory.getLogger(XoTaskWaiterRetryTest.class), killed::get);
        Thread.startVirtualThread(() -> {
            try {
                // the pauses are 1, 2 then 4 s: this lands in the third one
                Thread.sleep(3500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            killed.set(true);
        });
        var start = System.nanoTime();

        var e = assertThrows(IllegalStateException.class, () -> waiter.awaitEnd("t1", Duration.ofMinutes(5)));

        assertThat(e.getMessage(), containsString("Killed: stopped waiting"));
        assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis(), lessThan(5500L));
    }

    @Test
    void an_interruption_during_a_retry_pause_ends_the_wait() throws Exception {
        stub.on("GET", "/tasks/t1", Response.json(503, "{}"));
        var thrown = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().start(() -> {
            try {
                new XoTaskWaiter(client(stub.url()), LoggerFactory.getLogger(XoTaskWaiterRetryTest.class)).awaitEnd("t1", Duration.ofMinutes(5));
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        Eventually.await("a failed poll", () -> !stub.requests("GET", "/tasks/t1").isEmpty());
        Thread.sleep(200);

        thread.interrupt();

        assertThat(thread.join(Duration.ofSeconds(2)), is(true));
        assertThat(thrown.get(), instanceOf(InterruptedException.class));
    }

    @Test
    void a_connect_timeout_of_the_last_poll_cut_short_by_the_deadline_is_not_an_outage() throws Exception {
        var httpClient = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> pending = mock(HttpResponse.class);
        when(pending.statusCode()).thenReturn(200);
        when(pending.body()).thenReturn(taskJson("t1", "pending", "null").getBytes(StandardCharsets.UTF_8));
        var calls = new AtomicInteger();
        when(httpClient.send(any(), any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                return pending;
            }
            // a new connection that does not open within what is left of the wait
            Thread.sleep(invocation.<HttpRequest>getArgument(0).timeout().orElseThrow());
            throw new HttpConnectTimeoutException("HTTP connect timed out");
        });
        var apiClient = spy((XoApiClient) client(stub.url()).apiClient());
        doReturn(httpClient).when(apiClient).getHttpClient();
        var waiter = new XoTaskWaiter(new XoClient(apiClient), LoggerFactory.getLogger(XoTaskWaiterRetryTest.class), Duration.ofMillis(10));

        var e = assertThrows(XoTaskWaiter.TimeoutException.class, () -> waiter.awaitEnd("t1", Duration.ofSeconds(1)));

        assertThat(e.isUnreachable(), is(false));
        assertThat(e.getMessage(), containsString("The task is still running on XO"));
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

    @Test
    void until_xo_first_answers_a_connection_failure_is_only_tolerated_for_the_first_answer_tolerance() {
        var logs = new CopyOnWriteArrayList<String>();
        var waiter = shortOutageWaiter("http://127.0.0.1:1", logs, Duration.ofMinutes(5)).untilFirstAnswer(Duration.ofMillis(500));

        var e = assertThrows(IllegalStateException.class, () -> waiter.await("t1", Duration.ofMinutes(5)));

        assertThat(e.getMessage(), containsString("Gave up after PT0.5S"));
        assertThat(logs.stream().filter(line -> line.startsWith("warn: ")).toList(), hasSize(1));
        assertThat(logs.getFirst(), containsString("retrying for up to PT0.5S"));
    }

    @Test
    void a_gateway_error_counts_as_an_answer_of_xo() throws Exception {
        var calls = new AtomicInteger();
        var logs = new CopyOnWriteArrayList<String>();
        stub.on("GET", "/tasks/t1", request -> calls.incrementAndGet() <= 8 ? Response.json(503, "{}") : Response.json(200, taskJson("t1", "success", "{}")));
        // the pauses, from 10 ms and doubling, add up to far more than the first answer tolerance
        var waiter = shortOutageWaiter(stub.url(), logs, Duration.ofSeconds(30)).untilFirstAnswer(Duration.ofMillis(100));

        assertThat(waiter.await("t1", Duration.ofMinutes(1)).status(), is("success"));
        assertThat(logs.getFirst(), containsString("retrying for up to PT30S"));
    }

    @Test
    void after_a_first_answer_the_usual_tolerance_applies() throws Exception {
        var calls = new AtomicInteger();
        stub.on("GET", "/tasks/t1", request -> {
            var call = calls.incrementAndGet();
            if (call > 1 && call <= 8) {
                throw new IllegalStateException("simulated connection drop");
            }
            return Response.json(200, taskJson("t1", call == 1 ? "pending" : "success", "{}"));
        });
        var waiter = shortOutageWaiter(stub.url(), new CopyOnWriteArrayList<>(), Duration.ofSeconds(30)).untilFirstAnswer(Duration.ofMillis(100));

        assertThat(waiter.await("t1", Duration.ofMinutes(1)).status(), is("success"));
    }
}
