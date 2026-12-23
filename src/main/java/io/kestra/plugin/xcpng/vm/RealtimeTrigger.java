package io.kestra.plugin.xcpng.vm;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.conditions.ConditionContext;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.triggers.RealtimeTriggerInterface;
import io.kestra.core.models.triggers.TriggerContext;
import io.kestra.core.models.triggers.TriggerEvaluationResult;
import io.kestra.core.models.triggers.TriggerOutput;
import io.kestra.core.models.triggers.TriggerService;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.xcpng.XoClient;
import io.kestra.plugin.xcpng.XoClientFactory;
import io.kestra.plugin.xcpng.XoConnection;
import io.kestra.plugin.xcpng.XoEventStream;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import tech.vates.xenorchestra.client.ApiException;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Trigger a flow as soon as a VM is added, updated or removed",
    description = """
        Keeps a connection open to the Xen Orchestra event stream (`GET /rest/v0/events`, Server-Sent Events) and starts one execution for each VM change, \
        as it happens. It watches the same things as the polling `io.kestra.plugin.xcpng.vm.Trigger`, with the same `filter`, `fields`, `nameRegex` and `eventType` properties: \
        VMs are compared by id, only the requested `fields` count as a change, and a VM that stops matching `filter` or `nameRegex` is reported as `REMOVE`.

        **Realtime or polling?** Choose this trigger when the reaction must be immediate and nothing between the worker and XO cuts long-lived connections. \
        Choose the polling `Trigger` behind a reverse proxy, a load balancer or a firewall that closes idle or streaming HTTP connections, when a few seconds of delay do not matter, \
        or when changes made while Kestra is down must still be reported: the polling trigger keeps its last poll in the KV store, whereas this trigger keeps it in memory.

        On start it lists the VMs once as the baseline, and does not fire for them. XO pings every 30 seconds: when nothing at all arrives for `pingTimeout`, \
        or when the connection drops (XO also cuts a client that reads too slowly), the trigger reconnects with a growing delay (1 second, up to 1 minute), subscribes again, \
        and lists the VMs to report what changed while it was disconnected. A change seen both ways is reported once, and an event that may be older than the listing is checked with XO, so no older state is reported. \
        A VM is reported as `ADD` within a few seconds of its creation: the trigger also subscribes to its `type`, which is not part of the output unless listed in `fields`. \
        A forced stop goes `Running`, `Paused`, then `Halted` on XO, so watching `power_state` reports two `UPDATE`s for that one stop.

        When `filter` is set, XO cannot apply it to the event stream, so each event that changes a watched field costs one extra request asking XO whether that VM matches. \
        The fields a filter reads are not subscribed to unless they are also in `fields`, so the trigger then lists the VMs again every minute as well: \
        a change of a filter field that is not in `fields` is only seen at the next listing, up to a minute later, and a VM that starts matching and then changes before that listing is reported as `ADD`, not `UPDATE`. \
        Put the filter's fields in `fields` to avoid this delay.

        **A lost pool is not a deletion.** When XO loses its connection to a pool, it drops all the objects of that pool until it is back. Before reporting a `REMOVE`, \
        the trigger checks that XO still has the last known pool of the VM. If it does not, the VM is kept as known, nothing is reported and a `WARN` names the pool; \
        while VMs are held this way, the VMs are listed again every minute. Once the pool is back, such a VM is reported as `UPDATE` if it changed and `REMOVE` if it is gone. \
        So a pool removed for good from XO never yields `REMOVE` for its VMs. A `REMOVE` can also mean that the VM left `filter` or `nameRegex`: \
        check that the VM is really gone before any destructive action.

        Only VMs already known are protected. A pool that XO has not connected when the trigger takes its baseline, at each start or restart (not on a reconnect of the event stream), for example when Kestra and XO restart together, is not in it: \
        when the pool comes back, each of its VMs is reported as `ADD`.

        On Kestra 2.0.16 and 2.1.1 (where this was observed), saving a flow whose realtime trigger did not change starts a second listener without stopping the first, so each event runs the flow twice until the worker restarts. \
        This is Kestra core behaviour, also seen with the Redis realtime trigger.

        A failure that retrying quickly cannot fix (refused credentials or permissions such as `401` or `403`, a `404` or `501` from an older XO, a redirect, an answer that is not an event stream, a refused subscription or listing, a refused certificate, or an invalid property) \
        does not fail the trigger, because Kestra restarts a failed realtime trigger at once. It is logged once at `ERROR` with what to fix (again only when the message changes), and the trigger tries again every minute, so it recovers by itself once the cause is fixed. \
        No execution is created for such a failure: check the trigger logs.

        Stopping or killing the trigger removes the subscription and closes the connection.

        Required XO permission: read access to the VMs and to their pools, as for the polling `Trigger`. When reading a pool answers `403`, \
        a lost pool cannot be told from a deletion and its VMs are reported as `REMOVE`."""
)
@Plugin(
    examples = {
        @Example(
            title = "Log every new VM as soon as it is created",
            full = true,
            code = """
                id: xcpng_new_vm
                namespace: company.team

                triggers:
                  - id: new_vm
                    type: io.kestra.plugin.xcpng.vm.RealtimeTrigger
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    eventType:
                      - ADD

                tasks:
                  - id: log
                    type: io.kestra.plugin.core.log.Log
                    message: "New VM {{ trigger.vm.name_label }} ({{ trigger.id }})"
                """
        ),
        @Example(
            title = "React when a production web VM changes power state",
            full = true,
            code = """
                id: xcpng_power_state_realtime
                namespace: company.team

                triggers:
                  - id: power_changes
                    type: io.kestra.plugin.xcpng.vm.RealtimeTrigger
                    url: https://xo.example.org
                    token: "{{ secret('XO_TOKEN') }}"
                    filter: "tags:prod"
                    fields:
                      - id
                      - name_label
                      - power_state
                      - tags
                    nameRegex: "^web-"
                    eventType:
                      - UPDATE

                tasks:
                  - id: log
                    type: io.kestra.plugin.core.log.Log
                    message: "{{ trigger.vm.name_label }} is now {{ trigger.vm.power_state }}"
                """
        )
    }
)
public class RealtimeTrigger extends AbstractVmTrigger implements RealtimeTriggerInterface, TriggerOutput<RealtimeTrigger.Output> {
    private static final String COLLECTION = "VM";
    private static final Duration DEFAULT_PING_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration INITIAL_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(1);
    // a connection that lasted this long was healthy: a later drop starts the backoff over
    private static final Duration STABLE_AFTER = Duration.ofSeconds(30);
    private static final Duration POLL = Duration.ofMillis(500);
    private static final Duration KILL_WAIT = Duration.ofSeconds(5);
    private static final Duration XO_PING_INTERVAL = Duration.ofSeconds(30);
    // XO sends no event for a change of a field that only the filter reads: listing again is how it gets seen
    private static final Duration FILTER_RESYNC_INTERVAL = Duration.ofMinutes(1);

    @Schema(
        title = "Ping timeout",
        description = """
            How long the stream may stay completely silent before the connection is considered dead and reopened. XO pings every 30 seconds, so it must be longer than 30 seconds. \
            Defaults to 90 seconds."""
    )
    @PluginProperty(group = "advanced")
    private Property<Duration> pingTimeout;

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicBoolean isActive = new AtomicBoolean(true);

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicBoolean isRunning = new AtomicBoolean(false);

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient CountDownLatch waitForTermination = new CountDownLatch(1);

    // the wait after a failure that would repeat: only tests shorten it
    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Duration> retryDelay = new AtomicReference<>(MAX_BACKOFF);

    void retryDelay(Duration delay) {
        retryDelay.set(delay);
    }

    // how often the VMs are listed again when a `filter` is set or VMs of a lost pool are held: only tests shorten it
    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Duration> resyncInterval = new AtomicReference<>(FILTER_RESYNC_INTERVAL);

    void resyncInterval(Duration interval) {
        resyncInterval.set(interval);
    }

    // how long a synced connection lasts before a drop starts the backoff over: only tests shorten it
    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Duration> stableAfter = new AtomicReference<>(STABLE_AFTER);

    void stableAfter(Duration duration) {
        stableAfter.set(duration);
    }

    // `pingTimeout` must be longer than this: only tests lower it
    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Duration> pingTimeoutFloor = new AtomicReference<>(XO_PING_INTERVAL);

    void pingTimeoutFloor(Duration floor) {
        pingTimeoutFloor.set(floor);
    }

    // nothing here throws: Kestra restarts a realtime trigger that fails about once a second, so even an invalid property is retried by the listener
    @Override
    public Publisher<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) {
        var runContext = conditionContext.getRunContext();
        var logger = runContext.logger();

        return Flux.create(emitter -> {
            isRunning.set(true);
            emitter.onDispose(() -> isActive.set(false));
            try {
                new Listener(runContext, logger, emitter, conditionContext).listen();
                emitter.complete();
            } catch (Throwable e) {
                logger.error("The VM event stream cannot continue: {}", e.getMessage());
                emitter.error(e);
            } finally {
                waitForTermination.countDown();
            }
        });
    }

    private enum Listing {
        ON_CONNECT, AFTER_OVERFLOW, PERIODIC
    }

    private final class Listener {
        private final RunContext runContext;
        private final Logger logger;
        private final FluxSink<TriggerEvaluationResult> emitter;
        private final ConditionContext conditionContext;
        private VmWatch watch;
        private Set<EventType> eventTypes;
        private Duration ping;

        private Listener(RunContext runContext, Logger logger, FluxSink<TriggerEvaluationResult> emitter, ConditionContext conditionContext) {
            this.runContext = runContext;
            this.logger = logger;
            this.emitter = emitter;
            this.conditionContext = conditionContext;
        }

        private void configure() throws Exception {
            var rPingTimeout = runContext.render(XoConnection.uncached(pingTimeout)).as(Duration.class).orElse(DEFAULT_PING_TIMEOUT);
            var floor = pingTimeoutFloor.get();
            if (rPingTimeout.compareTo(floor) <= 0) {
                throw new IllegalArgumentException("'pingTimeout' must be longer than " + floor + " but was " + rPingTimeout
                    + ": Xen Orchestra only pings every " + XO_PING_INTERVAL.toSeconds() + " seconds, so a shorter one drops healthy connections");
            }
            ping = rPingTimeout;
            eventTypes = renderedEventTypes(runContext);
            watch = VmWatch.of(runContext, RealtimeTrigger.this);
        }

        private boolean running() {
            return isActive.get() && !emitter.isCancelled();
        }

        void listen() {
            var backoff = INITIAL_BACKOFF;
            String reported = null;
            while (running()) {
                // set once subscribed and listed: an attempt that never got there was not a healthy connection
                Long syncedAt = null;
                try {
                    // the watch holds the known VMs, so it is kept once it has them; until then, and for the connection always,
                    // properties are rendered on each attempt to pick up a fixed value
                    if (watch == null || !watch.hasBaseline()) {
                        configure();
                    }
                    try (var client = XoClientFactory.create(XoConnection.of(runContext, RealtimeTrigger.this));
                         var stream = XoEventStream.open(client, COLLECTION, watch.subscribedFields(), ping, logger)) {
                        sync(client, Listing.ON_CONNECT);
                        syncedAt = System.nanoTime();
                        reported = null;
                        consume(client, stream);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    isActive.set(false);
                } catch (IOException e) {
                    if (!running()) {
                        return;
                    }
                    if (syncedAt != null && Duration.ofNanos(System.nanoTime() - syncedAt).compareTo(stableAfter.get()) >= 0) {
                        backoff = INITIAL_BACKOFF;
                    }
                    logger.warn("Lost the Xen Orchestra event stream: {}. Reconnecting in {}", withoutPeriod(e.getMessage()), backoff);
                    pause(backoff);
                    backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
                } catch (Exception e) {
                    if (!running()) {
                        return;
                    }
                    var message = withoutPeriod(Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
                    var delay = retryDelay.get();
                    if (message.equals(reported)) {
                        logger.debug("The VM event trigger still cannot run: {}", message);
                    } else {
                        logger.error("The VM event trigger cannot run: {}. Retrying every {} until this is fixed", message, delay);
                        reported = message;
                    }
                    pause(delay);
                }
            }
        }

        // the stream is already subscribed: what changes from here on is queued. VmWatch does not trust the events
        // queued before this listing, which may describe an older state than the one just reported
        private void sync(XoClient client, Listing listing) throws IOException {
            try {
                if (!watch.hasBaseline()) {
                    logger.info("Watching {} VM(s), listening for Xen Orchestra events", watch.baseline(client));
                    return;
                }
                var changes = watch.resync(client);
                switch (listing) {
                    case ON_CONNECT -> logger.info("Reconnected to the Xen Orchestra event stream, {} VM change(s) happened in the meantime", changes.size());
                    case AFTER_OVERFLOW -> logger.info("Caught up after the dropped events, {} VM change(s) found", changes.size());
                    case PERIODIC -> {
                        if (changes.isEmpty()) {
                            logger.debug("Periodic listing of the VMs: no change");
                        } else {
                            logger.info("Periodic listing of the VMs found {} change(s)", changes.size());
                        }
                    }
                }
                changes.forEach(this::emit);
            } catch (ApiException e) {
                throw XoEventStream.failure("list /vms", e, StringUtils.isNotBlank(watch.filter()));
            }
        }

        private void consume(XoClient client, XoEventStream stream) throws IOException, InterruptedException {
            while (running()) {
                var event = stream.next(POLL);
                if (event != null && XoEventStream.OVERFLOW.equals(event.name())) {
                    logger.warn("Events were dropped because they arrived faster than they were handled: listing the VMs again to catch up");
                    sync(client, Listing.AFTER_OVERFLOW);
                } else if (event != null && !"init".equals(event.name())) {
                    handle(client, event);
                }
                // checked after every event too, so that a busy stream does not hold the listing back
                if ((StringUtils.isNotBlank(watch.filter()) || watch.holding()) && watch.sinceListed().compareTo(resyncInterval.get()) >= 0) {
                    sync(client, Listing.PERIODIC);
                }
            }
        }

        private void handle(XoClient client, XoEventStream.Event event) throws IOException {
            try {
                var data = JacksonMapper.ofJson().readTree(event.data());
                watch.apply(client, event.name(), data, event.receivedAt()).ifPresent(this::emit);
            } catch (JsonProcessingException e) {
                logger.warn("Ignoring a '{}' event that is not valid JSON: {}", event.name(), e.getOriginalMessage());
            } catch (ApiException e) {
                throw XoEventStream.failure("list /vms", e, StringUtils.isNotBlank(watch.filter()));
            }
        }

        private void emit(Change change) {
            if (!eventTypes.contains(change.getEventType())) {
                logger.debug("{} VM {}, not among the requested event types", change.getEventType(), change.getId());
                return;
            }
            logger.info("{} VM {}", change.getEventType(), change.getId());
            var output = Output.builder().id(change.getId()).eventType(change.getEventType()).vm(change.getVm()).build();
            emitter.next(TriggerService.generateRealtimeEvaluationResult(RealtimeTrigger.this, conditionContext, output));
        }

        // in short slices so that a stop is not held back by a long delay
        private void pause(Duration duration) {
            var deadline = System.nanoTime() + duration.toNanos();
            while (running() && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    isActive.set(false);
                }
            }
        }
    }

    // for a message that a log line follows with its own period
    private static String withoutPeriod(String message) {
        return StringUtils.removeEnd(message, ".");
    }

    /**
     * {@inheritDoc}
     **/
    @Override
    public void kill() {
        stop(true);
    }

    /**
     * {@inheritDoc}
     **/
    @Override
    public void stop() {
        stop(false); // must be non-blocking
    }

    // the listening thread notices within half a second, unsubscribes and closes the stream itself
    private void stop(boolean wait) {
        isActive.set(false);
        if (!wait || !isRunning.get()) {
            return;
        }
        try {
            // bounded: a listener inside a slow call to XO stops as soon as that call returns
            waitForTermination.await(KILL_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(
            title = "VM id",
            description = """
                Id of the VM that changed."""
        )
        private final String id;

        @Schema(
            title = "Event type",
            description = """
                `ADD`, `UPDATE` or `REMOVE`."""
        )
        private final EventType eventType;

        @Schema(
            title = "VM fields",
            description = """
                The watched fields of the VM, as last seen. For `REMOVE`, their last known values."""
        )
        private final Map<String, Object> vm;
    }
}
