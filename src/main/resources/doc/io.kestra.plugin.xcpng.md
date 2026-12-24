# How to use the XCP-ng plugin

This plugin manages [XCP-ng](https://xcp-ng.org) virtual machines through [Xen Orchestra](https://xen-orchestra.com) (XO), using its REST API (`/rest/v0`) and the official generated Java SDK. It requires Kestra 2.0.0 or later and Xen Orchestra 6.11.0 or later (REST API 0.43.1). On an older Xen Orchestra, a missing endpoint answers `404` or `501`, and the error message names this minimum.

## Authentication

Every task takes the same connection properties:

- `url` (required): base URL of Xen Orchestra, for example `https://xo.example.org`. The `/rest/v0` suffix and a trailing slash are optional.
- `token`: XO authentication token. Preferred, because it is revocable and exposes no password. Secret.
- `username` and `password`: basic authentication, as an alternative to `token`. Secret.
- `insecure`: skips TLS certificate and host name verification for the calls of the task. Defaults to `false`. Only use it for a self-signed Xen Orchestra appliance you trust, or add its CA to the worker's trust store.

Set exactly one authentication form: `token`, or `username` with `password`. Setting both, or neither, fails before any call is made.

Store credentials as [secrets](https://kestra.io/docs/concepts/secret) and set the connection on each task. Kestra 2.0 removed `pluginDefaults`, so a flow-level `variables` entry avoids repeating the URL:

```yaml
id: xcpng_example
namespace: company.team

variables:
  xo_url: https://xo.example.org

tasks:
  - id: list
    type: io.kestra.plugin.xcpng.vm.ListVms
    url: "{{ vars.xo_url }}"
    token: "{{ secret('XO_TOKEN') }}"
```

In Enterprise Edition, a [Policy](https://kestra.io/docs/enterprise/governance/policies) can inject these values into every task. See the [plugin defaults removal](https://kestra.io/docs/migration-guide/v2.0.0/plugin-defaults-removed) migration page.

The calls go straight from the worker to the `url`, so they are not covered by Kestra's HTTP allow-list: restrict outbound access at the network level if you need to. The `url` must not carry a query string, a fragment or `user:password@` credentials.

A non-admin token is limited by its XO ACLs and RBAC privileges. A `403` error means the user lacks the permission listed in the task description.

## Asynchronous actions

Starting, stopping, cloning, snapshotting or migrating a VM returns an XO task. Those tasks share two properties:

- `waitForCompletion` (default `true`): wait until the XO task succeeds, and fail if it fails with the XO error message.
- `waitTimeout` (default `PT30M`, `PT2H` for `backup.RunBackupJob`, `PT6H` for `pool.RollingUpdate`): maximum wait. When it expires the Kestra task fails but the XO task keeps running; its `taskId` is logged. An XO that is unreachable, or answers `502`, `503` or `504` (a restart, a proxy), does not fail a waiting task at once: the task retries with a growing pause (1 second, up to 30 seconds) for up to 5 minutes in a row, never beyond its own wait timeout, so that a short outage does not fail a long operation XO is still running. The call that starts the action is not retried. A refused certificate fails at once; any other TLS failure (a connection closed during the handshake) is retried like an outage. `task.WaitForTask`, whose polls are its first calls to XO, only retries a connection failure for 30 seconds until XO has answered once, so that a wrong `url` fails early (a gateway error counts as an answer). This is separate from the generic `timeout` property of Kestra tasks, which kills the Kestra task and asks XO to abort the XO task.

Their outputs always include `taskId` and `status` (`success`, or `pending` with `waitForCompletion: false`). A failed or interrupted XO task fails the Kestra task. With `waitForCompletion: false` the task returns immediately and `task.WaitForTask` can pick the XO task up later. Killing a waiting Kestra task stops it and asks XO to abort the XO task, which XO may not do: it can refuse the request (logged as a WARN) or only record it.

## Tasks

### `vm`

- `ListVms`: lists VMs with `fields`, `filter` (XO live-filter syntax), `limit` (1000 by default, raise it to get more) and `fetchType` (`FETCH`, `FETCH_ONE`, `STORE`, `NONE`). Use `fetchType: STORE` on large estates.
- `GetVm`: returns the main attributes of a VM. `waitForIp` polls until the guest tools report an address, which is exposed in `addresses`.
- `CreateVm`: creates a VM from a `template` in a `poolId`. Pass the template `uuid` returned by `ListTemplates`; a `<poolId>-<uuid>` id of a built-in template is resolved to its `uuid` first. Returns `vmId`. Disks (`vdis`), network interfaces (`vifs`) and `install` use the field names of the XO `create_vm` API.
- `CloneVm`: fast clone by default, or a full copy to `srId`. Returns `vmId`.
- `UpdateVm`: updates fields and adds or removes tags. Synchronous.
- `DeleteVm`: deletes a VM. Synchronous.
- `StartVm`, `StopVm`, `RebootVm`, `SuspendVm`, `ResumeVm`, `PauseVm`, `UnpauseVm`: power actions. `StopVm` and `RebootVm` are clean by default and hard with `force: true`.
- `MigrateVm`: live migration to `hostId`, with optional storage and network mappings for cross-pool moves.

### `snapshot`

- `CreateVmSnapshot`: returns `snapshotId`.
- `ListVmSnapshots`: lists snapshots, optionally of one `vmId`.
- `DeleteVmSnapshot`: deletes a snapshot. Synchronous.
- `RevertVmSnapshot`: reverts a VM to `snapshotId`, optionally taking a snapshot of the current state first with `snapshotBefore`.

### `template`

- `ListTemplates`: lists VM templates.
- `DeleteTemplate`: deletes a template. XO refuses to delete its default templates.

### `backup`

Backups live in Xen Orchestra's own job engine: the plugin runs and reads them, it does not define them. Restoring a backup is not available in the XO REST API yet.

- `ListBackupJobs`: lists backup jobs. `jobType` is `VM`, `MIRROR`, `METADATA` or `ALL` (default). The property is not called `type` because Kestra uses that name for the task class.
- `RunBackupJob`: runs the backup job of a schedule (`scheduleId`). XO answers with a schedule run task that always succeeds, and the backup is a second task (`backup run`): with `waitForCompletion` the task finds that backup task (or, failing that, the backup log of the schedule, within `backupLookupTimeout`, 30 seconds by default), waits for it and fails with XO's message when the backup fails. `taskId` is the schedule run task, `backupTaskId` or `backupLogId` identify the backup. Once the schedule is started, finding and reading the backup tolerates an outage of XO like the other waits (5 minutes in a row, within `waitTimeout`), and that time does not count against `backupLookupTimeout`; the schedule is never started again. If the task gives up, the backup may still be running: check it with `GetBackupLogs` before starting it again, for example with a flow `retry`. With `waitForCompletion: false` only the schedule run task id is returned: check the outcome with `GetBackupLogs`, filtered on `scheduleId:<id> start:>={{ outputs.<task>.runStart }}`. `runStart` is the start time of the run on XO's own clock (epoch milliseconds, an output of `RunBackupJob` in both modes), so Kestra's clock does not matter. This assumes no other run of the same schedule overlaps it. Kill stops the Kestra task and asks XO to abort, but XO records the request without stopping a running backup: it keeps running on XO, and a WARN points to `GetBackupLogs` to read its outcome.
- `GetBackupLogs`: reads one backup log with `logId`, or lists logs with `filter`, `fields`, `limit` and `fetchType`, for example `filter: "status:failure"`. Add `tasks` to `fields` to get the per-VM outcome.
- `ListBackupArchives`: lists the VM backup archives, optionally only those of the `backupRepository` ids (a YAML list). XO lists nothing when no repository is given, so the task passes every repository id of `/backup-repositories` by default. XO reads the repositories to answer, so narrow it on large repositories.

Backup logs (`/backup-logs`) and backup jobs (`/backup-jobs`) are read as raw JSON: the SDK models cannot hold the nested `tasks` of a log nor the union of job types. A `jobType` other than `ALL` is applied as an XO `type` filter, combined with your `filter`. The deprecated `/backup/logs` and `/backup/jobs/*` routes are not used. Their payloads are returned as XO sends them.

### `pool`

- `ListPools`: lists pools with `fields`, `filter`, `limit` and `fetchType`, like `ListVms`.
- `GetMissingPatches`: lists the patches a pool has not installed (`poolId`), as XO reports them, in `patches` and `size`. An empty list means the pool is up to date. `fetchType` works as for the list tasks: `FETCH` (default) fills `patches`, `FETCH_ONE` `patch`, `STORE` writes them to an ION file (`uri`), `NONE` returns only `size`, which is always the number of missing patches.
- `RollingUpdate`: installs the missing patches on every host of a pool, one at a time (`poolId`). **It changes live infrastructure**: for each host XO disables it, live-migrates its VMs to the other hosts, installs the updates, reboots it and enables it again. Run it in a maintenance window, after `GetMissingPatches`. Every running VM must be able to leave its host (at least 2 hosts with shared storage, or halted VMs): otherwise, for example on a single-host pool, XO refuses with `CANNOT_EVACUATE_HOST` before patching or rebooting anything. `waitTimeout` defaults to `PT6H` (about a dozen hosts at 20 to 30 minutes each): raise it for a larger pool, or use `waitForCompletion: false` and `task.WaitForTask`. Killing the task asks XO to abort, which XO may refuse or only record, and an update stopped half way can leave a host disabled: check the pool in XO before running it again.

### `host`

- `ListHosts`: lists hosts with `fields`, `filter`, `limit` and `fetchType`. `enabled` is `false` for a disabled host.
- `DisableHost`: puts a host (`hostId`) in maintenance mode: it keeps its VMs but accepts no new one. With `evacuate: true`, XO also live-migrates its VMs to the other hosts of the pool so that it can be rebooted; if that fails, XO enables the host again. With `force: true` the host is disabled even if its VMs could not be evacuated: they keep running on it, and the task does not tell whether they moved, so check with `ListVms` (`$container`) before rebooting it.
- `EnableHost`: takes the host out of maintenance mode. Evacuated VMs are not moved back.

`ListPools`, `ListHosts` and `GetMissingPatches` are read as raw JSON: pool and host objects are large and the SDK models would drop fields. Both host actions are XO tasks, with the usual `waitForCompletion` and `waitTimeout`. XO ends the task slightly before it shows the new state of the host, so when waiting the task also reads the host until `enabled` has changed (10 seconds at most, or until XO refuses the read with a `4xx`, then it logs a warning and succeeds) and outputs it as `enabled`.

### `task`

- `WaitForTask`: waits for an XO `taskId`.
- `AbortTask`: asks XO to abort a running XO `taskId` and fails if XO does not end it as `interrupted`.

## Triggers

### `vm.Trigger`

Polls `GET /vms` every `interval` (1 minute by default) and starts one execution with the VMs that changed since the previous poll. Properties: `filter` (XO live filter), `fields` (what to fetch and compare, `id`, `name_label` and `power_state` by default), `nameRegex` (searched in `name_label`), `eventType` (`ADD`, `UPDATE`, `REMOVE`, all by default) and `emitOnFirstRun` (`false` by default).

- VMs are compared by id: a rename is an `UPDATE` when `name_label` is in `fields`, and nothing otherwise. Only the requested `fields` are compared.
- The previous poll is kept in the namespace KV store under a key starting with `xcpng_vm_trigger_`, and advanced on every poll, even when no event matches `eventType`. The first poll records that baseline and does not fire. Changing `filter`, `fields` or `nameRegex` records a new baseline instead of reporting a difference.
- A VM that stops matching `filter` or `nameRegex` is reported as `REMOVE`. A failed poll leaves the state untouched. A VM of a pool XO lost is not removed, see [lost pools](#lost-pools).
- Outputs: `vms`, a list of `{id, eventType, vm}` where `vm` holds the watched fields (the last known ones for `REMOVE`), and `size`.
- Polling cannot see a change that is undone between two polls. Use `vm.RealtimeTrigger` to react as the changes happen.
- XO permission: read access to the VMs and to their pools.

### `vm.RealtimeTrigger`

Opens the Xen Orchestra event stream (`GET /rest/v0/events`, Server-Sent Events), subscribes to the `VM` collection and starts one execution per matching event, as it happens. It takes the same `filter`, `fields`, `nameRegex` and `eventType` as `vm.Trigger`, with the same meaning (VMs compared by id, only `fields` count as a change, a VM leaving `filter` or `nameRegex` is a `REMOVE`), plus `pingTimeout` (`PT90S` by default, longer than `PT30S`).

**Choosing between the two.** Use `vm.RealtimeTrigger` when the reaction must be immediate and nothing between the worker and XO cuts long-lived connections. Use `vm.Trigger` behind a reverse proxy, load balancer or firewall that closes idle or streaming HTTP connections, when a few seconds of delay are fine, or when changes made while Kestra is down must still be reported: the polling trigger keeps its last poll in the KV store, the realtime trigger keeps it in memory.

- On start it lists the VMs once and records them as the baseline, silently. There is no `emitOnFirstRun`: after a Kestra restart, what changed in the meantime is not reported.
- XO pings every 30 seconds. After `pingTimeout` without any line, after the connection drops, or when XO cuts a client that reads too slowly (above 20 MiB buffered), the trigger waits 1 second (doubling up to 1 minute while it keeps failing), reconnects, subscribes again, and lists the VMs to report what changed while it was away. A change seen both ways is reported once, and an event that may be older than that listing (received less than a second after XO answered it) is checked with XO instead of trusted, so no older state is reported. A single line or event over 4 MiB of characters also counts as a broken stream and reconnects.
- XO sends no `add` on the VM collection for a VM made by `create_vm` (the `CreateVm` task), only an `update` once a subscribed field changes. The trigger therefore also subscribes to `type`, which XO reports a few seconds after the creation, so the VM is an `ADD` then. `type` is neither output nor compared unless listed in `fields`.
- A forced stop goes `Running`, `Paused`, then `Halted` on XO: watching `power_state` gives two `UPDATE`s for one stop.
- XO subscriptions cannot filter: with `filter` set, every event that changes a watched field makes the trigger ask XO whether that VM matches the filter (one small request per event). The fields a filter reads are not subscribed to unless they are also in `fields`, so XO sends no event when only one of them changes: with `filter` set, the trigger also lists the VMs again every minute. Such a change is therefore seen up to a minute later, and a VM that starts matching and then changes before that listing is reported as `ADD`, not `UPDATE`. Put the filter's fields in `fields` (for example `tags` with `filter: "tags:prod"`) to avoid this delay. Without `filter`, the events alone are enough and the VMs are not listed periodically, except while VMs of a [lost pool](#lost-pools) are held.
- Network errors and `5xx` (except `501`) are retried with the backoff above. The delay starts over from 1 second only after a connection that stayed up 30 seconds once subscribed and listed. A failure that would repeat (`401`, `403`, `404`, `501`, a redirect (not followed: check `url`), an answer that is not an event stream, a refused subscription or listing, a refused certificate, an invalid property) does not fail the trigger, because Kestra restarts a failed realtime trigger about once a second. The trigger logs it once at `ERROR` with XO's message and hint (a `404` or `501` names the minimum XO version), again only when the message changes (identical ones at `DEBUG`), and tries again every minute, rendering the properties again each time, so a corrected secret or KV value is picked up (the watch properties are kept once the first listing has succeeded). It recovers by itself once the cause is fixed. No execution is created for such a failure: watch the trigger logs.
- Stopping or killing the trigger removes the subscription and closes the connection.
- **Duplicate executions after saving a flow.** On Kestra up to 2.0.17 and 2.1.2, saving a flow without changing anything in it starts one more listener without stopping the first, so each event runs the flow once per listener. The extra listener keeps firing after the trigger is disabled or the flow is deleted, until the worker restarts. This is a [Kestra core issue](https://github.com/kestra-io/kestra/issues/23734) that affects every realtime trigger. Saving an actual change to the flow does not add a listener.
- XO permission: read access to the VMs and to their pools. The stream is opened with the same credentials and `insecure` setting as the other tasks, so the same ACLs apply.
- Outputs: `id`, `eventType` and `vm` (the watched fields, the last known ones for `REMOVE`). Unlike `vm.Trigger`, one execution is started per event, so there is no `vms` list.

### Lost pools

When XO loses its connection to a pool, it drops every object of the pool from its view until it is back, which looks like the deletion of all its VMs. Both triggers therefore keep the last known pool of each VM (it is not part of the output unless `$pool` is in `fields`) and, before reporting a `REMOVE`, check that XO still has that pool:

- XO has no such pool (`404`): the VM is kept as known, nothing is reported and a `WARN` names the pool and the number of VMs held. `vm.RealtimeTrigger` then lists the VMs every minute until none is held.
- The pool is there: the VM is read once more, and `REMOVE` is reported only if XO still does not have it. A VM deleted while its pool was lost is reported once the pool is back, and one that changed is an `UPDATE`.
- XO refuses to show the pool (`403`): a lost pool cannot be told from a deletion, so `REMOVE` is reported. Give the user of the trigger read access to the pools.
- The check fails otherwise: the poll or the connection fails and nothing is recorded, so it is checked again next time.

A pool removed for good from XO never yields `REMOVE` for its VMs. A `REMOVE` can also mean that the VM left `filter` or `nameRegex`: check that the VM is really gone before running a destructive action on it.

Only VMs already known are protected. A pool that XO has not connected when a baseline is taken is not in it, and each of its VMs is reported as `ADD` when the pool comes back. `vm.RealtimeTrigger` takes a new baseline at each start or restart (not on a reconnect of the event stream), for example when Kestra and XO restart together. `vm.Trigger` records one at its first poll, and again after a change of `filter`, `fields` or `nameRegex` or an unreadable stored state: a Kestra restart alone does not.
