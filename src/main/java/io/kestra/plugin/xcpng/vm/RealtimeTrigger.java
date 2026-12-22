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
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
        When `filter` is set, XO cannot apply it to the event stream, so each event that changes a watched field costs one extra request asking XO whether that VM matches.

        Stopping or killing the trigger removes the subscription and closes the connection. A refused connection (`401`, `403`, `404`) or a refused subscription fails the trigger with XO's message instead of retrying forever.

        Required XO permission: read access to the VMs, as for the polling `Trigger`."""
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
    private static final Duration KILL_WAIT = Duration.ofSeconds(15);

    @Schema(
        title = "Ping timeout",
        description = """
            How long the stream may stay completely silent before the connection is considered dead and reopened. XO pings every 30 seconds, so keep this above that. \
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

    @Override
    public Publisher<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) throws Exception {
        var runContext = conditionContext.getRunContext();
        var rPingTimeout = runContext.render(pingTimeout).as(Duration.class).orElse(DEFAULT_PING_TIMEOUT);
        if (rPingTimeout.isZero() || rPingTimeout.isNegative()) {
            throw new IllegalArgumentException("'pingTimeout' must be positive but was " + rPingTimeout);
        }
        var watch = VmWatch.of(runContext, this);
        var rEventTypes = renderedEventTypes(runContext);
        var connection = XoConnection.of(runContext, this);
        var logger = runContext.logger();

        return Flux.create(emitter -> {
            isRunning.set(true);
            emitter.onDispose(() -> isActive.set(false));
            try {
                var listener = new Listener(connection, watch, rEventTypes, rPingTimeout, logger, emitter, conditionContext);
                listener.listen();
                emitter.complete();
            } catch (Throwable e) {
                logger.error("The VM event stream cannot continue: {}", e.getMessage());
                emitter.error(e);
            } finally {
                waitForTermination.countDown();
            }
        });
    }

    private final class Listener {
        private final XoConnection connection;
        private final VmWatch watch;
        private final Set<EventType> eventTypes;
        private final Duration ping;
        private final Logger logger;
        private final FluxSink<TriggerEvaluationResult> emitter;
        private final ConditionContext conditionContext;

        private Listener(XoConnection connection, VmWatch watch, Set<EventType> eventTypes, Duration ping, Logger logger, FluxSink<TriggerEvaluationResult> emitter, ConditionContext conditionContext) {
            this.connection = connection;
            this.watch = watch;
            this.eventTypes = eventTypes;
            this.ping = ping;
            this.logger = logger;
            this.emitter = emitter;
            this.conditionContext = conditionContext;
        }

        private boolean running() {
            return isActive.get() && !emitter.isCancelled();
        }

        void listen() {
            var backoff = INITIAL_BACKOFF;
            while (running()) {
                var openedAt = System.nanoTime();
                try (var client = XoClientFactory.create(connection);
                     var stream = XoEventStream.open(client, COLLECTION, watch.fetchedFields(), ping, logger)) {
                    sync(client);
                    consume(client, stream);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    isActive.set(false);
                } catch (IOException e) {
                    if (!running()) {
                        return;
                    }
                    if (Duration.ofNanos(System.nanoTime() - openedAt).compareTo(STABLE_AFTER) >= 0) {
                        backoff = INITIAL_BACKOFF;
                    }
                    logger.warn("Lost the Xen Orchestra event stream: {}. Reconnecting in {}", e.getMessage(), backoff);
                    pause(backoff);
                    backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
                }
            }
        }

        // the stream is already subscribed: what changes from here on is queued. VmWatch does not trust the events
        // queued before this listing, which may describe an older state than the one just reported
        private void sync(XoClient client) throws IOException {
            try {
                if (!watch.hasBaseline()) {
                    logger.info("Watching {} VM(s), listening for Xen Orchestra events", watch.baseline(client));
                    return;
                }
                var changes = watch.resync(client);
                logger.info("Reconnected to the Xen Orchestra event stream, {} VM change(s) happened in the meantime", changes.size());
                changes.forEach(this::emit);
            } catch (ApiException e) {
                throw XoEventStream.failure("list /vms", e, StringUtils.isNotBlank(watch.filter()));
            }
        }

        private void consume(XoClient client, XoEventStream stream) throws IOException, InterruptedException {
            while (running()) {
                var event = stream.next(POLL);
                if (event == null) {
                    continue;
                }
                if (XoEventStream.OVERFLOW.equals(event.name())) {
                    logger.warn("Events were dropped because they arrived faster than they were handled: listing the VMs again to catch up");
                    sync(client);
                } else if (!"init".equals(event.name())) {
                    handle(client, event);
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
