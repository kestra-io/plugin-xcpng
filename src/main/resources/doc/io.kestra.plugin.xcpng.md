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
- `waitTimeout` (default `PT30M`, `PT2H` for `backup.RunBackupJob`): maximum wait. When it expires the Kestra task fails but the XO task keeps running; its `taskId` is logged. This is separate from the generic `timeout` property of Kestra tasks, which kills the Kestra task and asks XO to abort the XO task.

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
- `RunBackupJob`: runs the backup job of a schedule (`scheduleId`). XO answers with a schedule run task that always succeeds, and the backup is a second task (`backup run`): with `waitForCompletion` the task finds that backup task (or, failing that, the backup log of the schedule, within `backupLookupTimeout`, 30 seconds by default), waits for it and fails with XO's message when the backup fails. `taskId` is the schedule run task, `backupTaskId` or `backupLogId` identify the backup. With `waitForCompletion: false` only the schedule run task id is returned: check the outcome with `GetBackupLogs`, filtered on `scheduleId:<id> start:>={{ outputs.<task>.runStart }}`. `runStart` is the start time of the run on XO's own clock (epoch milliseconds, an output of `RunBackupJob` in both modes), so Kestra's clock does not matter. This assumes no other run of the same schedule overlaps it. Kill stops the Kestra task and asks XO to abort, but XO records the request without stopping a running backup: it keeps running on XO, and a WARN points to `GetBackupLogs` to read its outcome.
- `GetBackupLogs`: reads one backup log with `logId`, or lists logs with `filter`, `fields`, `limit` and `fetchType`, for example `filter: "status:failure"`. Add `tasks` to `fields` to get the per-VM outcome.
- `ListBackupArchives`: lists the VM backup archives, optionally only those of the `backupRepository` ids (a YAML list). XO lists nothing when no repository is given, so the task passes every repository id of `/backup-repositories` by default. XO reads the repositories to answer, so narrow it on large repositories.

Backup logs (`/backup-logs`) and backup jobs (`/backup-jobs`) are read as raw JSON: the SDK models cannot hold the nested `tasks` of a log nor the union of job types. A `jobType` other than `ALL` is applied as an XO `type` filter, combined with your `filter`. The deprecated `/backup/logs` and `/backup/jobs/*` routes are not used. Their payloads are returned as XO sends them.

### `task`

- `WaitForTask`: waits for an XO `taskId`.
- `AbortTask`: asks XO to abort a running XO `taskId` and fails if XO does not end it as `interrupted`.

## Triggers

### `vm.Trigger`

Polls `GET /vms` every `interval` (1 minute by default) and starts one execution with the VMs that changed since the previous poll. Properties: `filter` (XO live filter), `fields` (what to fetch and compare, `id`, `name_label` and `power_state` by default), `nameRegex` (searched in `name_label`), `eventType` (`ADD`, `UPDATE`, `REMOVE`, all by default) and `emitOnFirstRun` (`false` by default).

- VMs are compared by id: a rename is an `UPDATE` when `name_label` is in `fields`, and nothing otherwise. Only the requested `fields` are compared.
- The previous poll is kept in the namespace KV store under a key starting with `xcpng_vm_trigger_`, and advanced on every poll, even when no event matches `eventType`. The first poll records that baseline and does not fire. Changing `filter`, `fields` or `nameRegex` records a new baseline instead of reporting a difference.
- A VM that stops matching `filter` or `nameRegex` is reported as `REMOVE`. A failed poll leaves the state untouched.
- Outputs: `vms`, a list of `{id, eventType, vm}` where `vm` holds the watched fields (the last known ones for `REMOVE`), and `size`.
- Polling cannot see a change that is undone between two polls. A realtime trigger is not available yet.
