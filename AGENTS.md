# Kestra XCP-ng Plugin

## What

- Manages XCP-ng virtual machines through Xen Orchestra (XO) and its REST API (`/rest/v0`), in the `io.kestra.plugin.xcpng` package tree.
- Sub packages: `vm` (list, get, create, clone, update, delete, power actions, migrate, the polling `Trigger` and the SSE `RealtimeTrigger`), `snapshot` (create, list, delete, revert), `template` (list, delete), `backup` (list jobs, run a schedule, read logs, list archives), `pool` (list, missing patches, rolling update), `host` (list, enable, disable) and `task` (wait for or abort an XO task).
- Requires Kestra 2.0.0 or later (Java 25), because the XO SDK ships Java 25 bytecode, and Xen Orchestra 6.11.0 or later (REST API 0.43.1), the version the plugin was validated against.

## Why

- Teams leaving VMware for XCP-ng lose their VM provisioning workflows and XO ships no workflow engine. This plugin lets a flow create, snapshot, migrate and delete VMs and wait for the XO tasks, next to approvals and calls to other systems.

## How

### Architecture

Single-module plugin. Source packages under `io.kestra.plugin`:

- `xcpng`: connection, client factory, task waiting and base classes (no task or trigger lives in the root package).
- `xcpng.vm`, `xcpng.snapshot`, `xcpng.template`, `xcpng.backup`, `xcpng.pool`, `xcpng.host`, `xcpng.task`: the tasks and the VM triggers.

The client is the official generated SDK `tech.vates:xenorchestra-generated-sdk` (package `tech.vates.xenorchestra.client`). Jackson is excluded from the SDK dependency because Kestra core provides it. The SDK types clone and snapshot as `void`, drops the 202 body, and mis-deserializes the `create_vm` answer, so `XoActions` posts those actions over the SDK's own HTTP client and reads the XO task id from the `{"taskId"}` body first, with the `Location` header as a fallback. `XoTaskWaiter` also reads tasks as raw JSON, because the task `result` can be an object or a plain id. Backup logs (`/backup-logs`) and all backup jobs (`/backup-jobs`, `jobType` becomes a `type` filter) are also read as raw JSON through `XoActions.getCollection` / `getObject`: the SDK models cannot deserialize the nested `tasks` of a backup log nor the `/backup-jobs` union.

The SDK cannot stream `GET /events` (`openSseConnection()` returns `void`), so `XoEventStream` reads it over the SDK `ApiClient` own HTTP client and request interceptor, which keeps the task-scoped TLS context and the authentication.

Credentials: `token` (preferred) or `username` with `password`, never both. `insecure: true` installs a trust-all `SSLContext` on that task's HTTP client only.

### Key Plugin Classes

- `io.kestra.plugin.xcpng.AbstractXoTask`: connection properties (`url`, `token`, `username`, `password`, `insecure`).
- `io.kestra.plugin.xcpng.AbstractXoAsyncTask`: adds `waitForCompletion` and `waitTimeout` (`defaultWaitTimeout()` is 30 minutes, overridden to 2 hours by `RunBackupJob` and 6 hours by `pool.RollingUpdate`), and on `kill()` asks XO to abort the XO task on a virtual thread (`kill()` returns at once, the run waits a bounded time for it before closing the client), reading the abort task: a refusal is a WARN, and a success only means XO recorded the request (XO does not stop a running backup).
- `io.kestra.plugin.xcpng.AbstractXoList`: `fields`, `filter`, `limit` and `fetchType` for the `List*` and `GetBackupLogs` tasks (its `store` helper also serves `pool.GetMissingPatches`); subclasses implement `fetch(RunContext, XoClient, ...)`.
- `io.kestra.plugin.xcpng.XoActions`: raw POST and GET helpers (task id from body, then `Location`).
- `io.kestra.plugin.xcpng.XoTaskWaiter`: long-polls `GET /tasks/{id}?wait=true`. It retries a connection failure or a `502`/`503`/`504` with a growing pause (up to 30 s) for up to 5 minutes without a break (`OUTAGE_TOLERANCE`, reset by a poll that gets through), never past the wait timeout; a certificate or trust failure (`XoErrors.isCertificateFailure`) is immediate, any other TLS failure is an outage. `untilFirstAnswer` (used by `task.WaitForTask` only, with `FIRST_ANSWER_TOLERANCE`, 30 s) shortens the tolerance for connection failures while XO has never answered; a gateway error counts as an answer. `TimeoutException.isUnreachable()` tells that the wait ran out during an outage.
- `io.kestra.plugin.xcpng.XoReads`: the same outage tolerance for reads outside the waiter (`RunBackupJob` after its schedule POST, which is never replayed): one instance per run, so an outage is not tolerated anew by each read, never past the deadline, `lost()` gives the outage time back to `backupLookupTimeout`. `XoOutage` holds what the waiter and `XoReads` share (what an outage is, the pauses).
- `io.kestra.plugin.xcpng.XoConnection` / `XoClientFactory`: validate the properties and build the SDK client.
- `io.kestra.plugin.xcpng.XoErrors`: maps SDK exceptions to actionable messages.
- `io.kestra.plugin.xcpng.vm.*`, `snapshot.*`, `template.*`, `task.WaitForTask`, `task.AbortTask`: the tasks.
- `io.kestra.plugin.xcpng.pool.ListPools`, `host.ListHosts`: `AbstractXoList` over `GET /pools` and `GET /hosts`, read as raw JSON because the typed models drop fields. `pool.GetMissingPatches` (`poolId`, `GET /pools/{id}/missing_patches`, raw JSON: the SDK model is a union of the XCP-ng and XenServer shapes; `fetchType` defaults to `FETCH`, `size` is always the full count).
- `io.kestra.plugin.xcpng.pool.RollingUpdate` (`poolId`, `POST /pools/{id}/actions/rolling_update`): async task with a 6 hour `defaultWaitTimeout()`, because XO disables, patches and reboots the hosts one at a time. `host.AbstractHostAction` (`hostId`) is the base of `host.EnableHost` and `host.DisableHost` (`evacuate`, `force`), which post `actions/enable|disable` through `XoActions.postForTaskId`, wait for the XO task, then poll `GET /hosts/{id}?fields=enabled` (10 s at most, stopped at once by a `4xx` other than `408` and `429` with `enabled` left empty, WARN only) because XO's view of the host lags behind the task.
- `io.kestra.plugin.xcpng.backup.ListBackupJobs` (`jobType` VM, MIRROR, METADATA, ALL), `RunBackupJob` (by `scheduleId`, `POST /schedules/{id}/actions/run`, then waits for the separate `backup run` task found by `BackupRuns`, or the backup log, reading through `XoReads`; with `waitForCompletion: false` its one read of the run start is a single attempt), `GetBackupLogs` (`logId`, or a list), `ListBackupArchives` (`backupRepository`).
- `io.kestra.plugin.xcpng.vm.AbstractVmTrigger`: connection and watch properties (`filter`, `fields`, `nameRegex`, `eventType`) shared by both VM triggers, with the `EventType` enum and the `Change` output item. `VmWatch` holds the rendered watch settings, the fetch of the watched VMs and the diff by VM id (`Trigger` and `RealtimeTrigger` both use it). It also guards `REMOVE` against a lost pool: XO `uninstall()` drops every object of a disconnected pool, the pool included. `$pool` is always fetched and subscribed (not output, not compared, not in `signature()`); a VM that XO no longer returns is only removed once `GET /pools/{id}` still answers and a second read (with the `filter`) lacks it. A `404` holds the VM (`Known.held`), a `403` removes it, any other failure propagates before any state changes. A VM returned but left out by `nameRegex` is removed without a check. A listing asks each pool once; realtime events reuse a `404` for 10 s (`GONE_MEMORY`, never a positive answer).
- `io.kestra.plugin.xcpng.vm.Trigger`: polling trigger on `GET /vms`. It diffs by VM id against the previous poll kept in the namespace KV store (key `xcpng_vm_trigger_<len>_<flowId>_<len>_<triggerId>`, value `signature`, `vms`, `pools` (VM id to pool id) and `held`; a state without the last two loads as is, and a change of either rewrites it), compares only the requested `fields`, and fires on `ADD`, `UPDATE` and `REMOVE`.
- `io.kestra.plugin.xcpng.vm.RealtimeTrigger`: `RealtimeTriggerInterface` trigger on the XO event stream, one execution per matching event (`id`, `eventType`, `vm`). It subscribes to the watched fields plus `type` (`VmWatch.subscribedFields()`): XO sends no `add` for a `create_vm` VM, and `type` is what makes it send an `update` seconds after the creation. Events of another collection are ignored. Properties are rendered with `XoConnection.uncached` (a `Property` otherwise keeps its first value): the connection on each attempt, the watch until it has its baseline. It lists the VMs once as a silent baseline and keeps the last known VMs in memory only (no KV state), so changes made while Kestra is down are not reported. `VmWatch.apply` folds each `add`, `update` or `remove` event into that state. An `add` or `update` event carries the full subscribed projection (XO `pick`s the fields off the object), so a watched field it lacks is gone. XO is asked about the one VM instead of trusting the event when a `filter` is set, because the subscription cannot filter, or when the event was read less than `VmWatch.SETTLE` (1 s) after XO answered for that VM (or for the list), because it may be older than that answer. With a `filter`, it also lists the VMs every minute (`FILTER_RESYNC_INTERVAL`, counted from the last listing), because a field only the filter reads is not subscribed; it does the same while VMs of a lost pool are held. `pingTimeout` must be longer than 30 s. On a drop, a ping timeout (`pingTimeout`, 90 s) or a queue overflow it reconnects with a backoff (1 s to 1 min, started over only after a connection that stayed up 30 s once synced), subscribes again and resyncs with `GET /vms`. `stop()` only flags the listener, which unsubscribes and closes the stream itself; `kill()` also waits for it, 5 s at most.
- `io.kestra.plugin.xcpng.XoEventStream`: one `GET /events` connection and its subscription (`POST /events/{connId}/subscriptions`, removed with `DELETE .../subscriptions/VM`). The wait for the response headers is bounded with `sendAsync`, never with a request timeout (from Java 26 it also covers the endless body). A reader thread parses lines (`SseParser`) into a bounded queue; a full queue drops the event and `next()` then returns the synthetic `overflow` event. Failures a retry can fix are `IOException` (including a line or event over the `SseParser` size cap), the others (`401`, `403`, `404`, `501`, a `3xx` redirect, a `200` that is not `text/event-stream`, a refused certificate) are `IllegalStateException`. `RealtimeTrigger` never passes a fatal one (nor an invalid property) to `emitter.error`, because Kestra core restarts a failed realtime trigger about once a second: it logs each new message once at `ERROR` and retries every minute.

### Project Structure

```
plugin-xcpng/
├── src/main/java/io/kestra/plugin/xcpng/        helpers and base classes
│   ├── vm/ snapshot/ template/ backup/          tasks and the VM triggers
│   ├── pool/ host/ task/                        tasks
├── src/main/resources/                          doc, icons, metadata
├── src/test/java/io/kestra/plugin/xcpng/        tests (XoStubServer is a JDK HttpServer stub)
├── docker-compose-ci.yml                        xo-api-sim simulator, pinned
├── build.gradle
└── README.md
```

### Important Commands

- Test: `./gradlew test`. `XoSimTest` needs the simulator: `.github/setup-unit.sh` (amd64 only), then `.github/cleanup-unit.sh`.
- Lint the plugin docs: `./gradlew lintPluginDocs`.

## Local rules

- Base the wording on the implemented packages and classes, not on template README text.
- Do not set a global JVM TLS property; TLS relaxation stays scoped to the task's client.
- Tasks stay stateless: build the SDK client in `run()`, keep nothing between runs. The polling trigger keeps its previous poll in the namespace KV store only; the realtime trigger keeps its state for the life of the listener and frees the stream on stop and kill.
- `type` is the task class in Kestra: a property selecting a kind of object is named after it (`jobType`), and an object id never uses `id` (`logId`, `scheduleId`).
- The simulator covers no backup endpoint, no `/events` route (`xo-api-sim` 0.4.0 excludes it, despite its README) and answers `501` to every action and to `missing_patches`: backup tasks, the realtime trigger, `GetMissingPatches`, `RollingUpdate`, `EnableHost` and `DisableHost` are tested on `XoStubServer` (`XoEventsStub` fakes the event stream) and need validation on a real XO before release. Only `ListPools` and `ListHosts` run on the simulator (fixtures `pools.json` and `hosts.json`).

## References

- https://kestra.io/docs/plugin-developer-guide
- https://kestra.io/docs/plugin-developer-guide/contribution-guidelines

## Agents

This is a Kestra plugin repository (`plugin-` prefix). Delegate coding tasks to the `kestra-plugins:developer` agent.
