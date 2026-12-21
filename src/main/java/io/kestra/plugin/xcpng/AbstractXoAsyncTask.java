package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.slf4j.Logger;
import tech.vates.xenorchestra.client.ApiClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractXoAsyncTask extends AbstractXoTask {
    private static final Duration ABORT_CONFIRMATION = Duration.ofSeconds(5);
    private static final Duration ABORT_JOIN_BOUND = ABORT_CONFIRMATION.plus(XoConnection.READ_TIMEOUT);

    @Schema(
        title = "Wait for the XO task to finish",
        description = """
            When `true` (default), the task waits until the XO task succeeds and fails if it fails. When `false`, it returns immediately with the `taskId` \
            and the status `pending`, so a later `io.kestra.plugin.xcpng.task.WaitForTask` can pick it up."""
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Boolean> waitForCompletion = Property.ofValue(true);

    @Schema(
        title = "Maximum wait for the XO task",
        description = """
            How long to wait for the XO task when `waitForCompletion` is `true`. Defaults to 30 minutes (2 hours for `RunBackupJob`). When it expires the Kestra task fails but the XO task \
            keeps running: its `taskId` is logged. This is separate from the generic task `timeout`, which kills the Kestra task and asks XO to abort the XO task."""
    )
    @PluginProperty(group = "execution")
    private Property<Duration> waitTimeout;

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<Runnable> killable = new AtomicReference<>();

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicBoolean isKilled = new AtomicBoolean(false);

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient ReentrantLock abortLock = new ReentrantLock();

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient Queue<Thread> abortThreads = new ConcurrentLinkedQueue<>();

    protected Duration defaultWaitTimeout() {
        return Duration.ofMinutes(30);
    }

    protected Duration renderedWaitTimeout(RunContext runContext) throws Exception {
        return runContext.render(waitTimeout).as(Duration.class).orElse(defaultWaitTimeout());
    }

    protected XoTaskResult await(RunContext runContext, XoClient client, String taskId) throws Exception {
        var rWait = runContext.render(waitForCompletion).as(Boolean.class).orElse(true);
        var rTimeout = renderedWaitTimeout(runContext);
        return guarded(runContext, client, taskId, "Xen Orchestra task {} started", waiter -> rWait ? waiter.await(taskId, rTimeout) : XoTaskResult.pending(taskId));
    }

    // judges no status so that the caller can build its own error; for a task the plugin did not create itself, hence the log wording
    protected XoTaskResult awaitEnded(RunContext runContext, XoClient client, String taskId, Duration timeout) throws Exception {
        return guarded(runContext, client, taskId, "Waiting for Xen Orchestra task {}", waiter -> waiter.awaitEnd(taskId, timeout));
    }

    @FunctionalInterface
    private interface Waiting {
        XoTaskResult run(XoTaskWaiter waiter) throws Exception;
    }

    private XoTaskResult guarded(RunContext runContext, XoClient client, String taskId, String logMessage, Waiting waiting) throws Exception {
        var logger = runContext.logger();
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalStateException("Xen Orchestra did not return a task id for this action, so there is nothing to wait for.");
        }
        logger.info(logMessage, taskId);

        onKill(() -> abort(client, taskId, logger));
        try {
            // a kill that landed while the action was being posted had no task to abort yet: onKill ran the abort
            if (killRequested()) {
                throw new IllegalStateException("Killed: Xen Orchestra task " + taskId + " was asked to abort");
            }
            return waiting.run(new XoTaskWaiter(client, logger, isKilled::get));
        } finally {
            clearOnKill();
        }
    }

    // for a custom wait loop: runs `abort` on kill (once), or at once when the kill came first
    protected void onKill(Runnable abort) {
        abortLock.lock();
        try {
            var once = new AtomicBoolean(false);
            killable.set(() -> {
                if (once.compareAndSet(false, true)) {
                    abort.run();
                }
            });
            if (isKilled.get()) {
                startAbort(killable.get());
            }
        } finally {
            abortLock.unlock();
        }
    }

    // waits, bounded, for an abort started by a kill so that the caller does not close the client under it
    protected void clearOnKill() {
        Collection<Thread> pending;
        abortLock.lock();
        try {
            killable.set(null);
            pending = new ArrayList<>(abortThreads);
            abortThreads.clear();
        } finally {
            abortLock.unlock();
        }
        joinAborts(pending);
    }

    protected boolean killRequested() {
        return isKilled.get();
    }

    // never blocks: the abort is a few HTTP round trips, so it runs on its own thread
    public void kill() {
        if (isKilled.compareAndSet(false, true)) {
            abortLock.lock();
            try {
                var abort = killable.get();
                if (abort != null) {
                    startAbort(abort);
                }
            } finally {
                abortLock.unlock();
            }
        }
    }

    // called with abortLock held, so clearOnKill either sees this thread or has already cleared the killable
    private void startAbort(Runnable abort) {
        abortThreads.add(Thread.ofVirtual().name("xcpng-abort").start(abort));
    }

    private static void joinAborts(Collection<Thread> threads) {
        var deadline = System.nanoTime() + ABORT_JOIN_BOUND.toNanos();
        var interrupted = false;
        for (var thread : threads) {
            while (thread.isAlive()) {
                var left = deadline - System.nanoTime();
                if (left <= 0) {
                    thread.interrupt();
                    break;
                }
                try {
                    thread.join(Duration.ofNanos(left));
                } catch (InterruptedException e) {
                    // the run thread is typically interrupted by the kill itself: keep waiting, the client must outlive the abort
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // XO runs the abort as a task of its own: it can fail, and a success only means XO recorded the request, not that the task stopped
    protected static void abort(XoClient client, String taskId, Logger logger) {
        try {
            var abortTaskId = XoActions.postForTaskId(client, "abort task " + taskId, "/tasks/" + ApiClient.urlEncode(taskId) + "/actions/abort", null);
            if (abortTaskId == null) {
                logger.warn("Abort requested for Xen Orchestra task {} but XO returned no abort task: it may keep running", taskId);
                return;
            }
            var outcome = new XoTaskWaiter(client, logger).awaitEnd(abortTaskId, ABORT_CONFIRMATION);
            switch (outcome.status()) {
                case "success" -> logger.info("Xen Orchestra accepted the request to abort task {}: XO may still let it finish", taskId);
                case "failure" -> logger.warn("Xen Orchestra refused to abort task {} ({}): it keeps running on XO", taskId, refusal(outcome.result()));
                default -> logger.warn("Abort of Xen Orchestra task {} ended as '{}': it may keep running on XO", taskId, outcome.status());
            }
        } catch (XoTaskWaiter.TimeoutException e) {
            logger.warn("Xen Orchestra did not confirm the abort of task {} within {}: it may keep running", taskId, ABORT_CONFIRMATION);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("Interrupted before the abort of Xen Orchestra task {} was confirmed: it may keep running", taskId);
        } catch (Exception e) {
            // a 404 means the task already finished; anything else is best effort during a kill
            logger.warn("Could not abort Xen Orchestra task {}: {}", taskId, e.getMessage());
        }
    }

    private static String refusal(Object result) {
        if (result instanceof Map<?, ?> map) {
            if (map.get("data") instanceof Map<?, ?> data && data.get("reason") != null) {
                return data.get("reason").toString();
            }
            if (map.get("message") != null) {
                return map.get("message").toString();
            }
        }
        return "no reason reported by XO";
    }
}
