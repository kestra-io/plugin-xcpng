# Xen Orchestra Java SDK: gaps found while integrating the REST API

Reviewed on 2026-12-23 against `tech.vates:xenorchestra-generated-sdk:0.2.0`
([`java-v0.2.0`](https://github.com/vatesfr/xenorchestra-generated-sdk/tree/java-v0.2.0), commit `00e6616`, generated from XO rest-api `0.43.1`).
The Java code and the spec are the same as in `0.1.0`, so everything below applies to both versions.
Links to the SDK are permalinks to that commit.

**Checked** means that the behaviour was reproduced by calling the `0.2.0` jar (with Jackson 2.21) against a local HTTP stub
that returns XO-shaped payloads. The other gaps were read from the spec or from the generated code.

## Summary

| # | Gap | Severity | Checked | Workaround in this plugin |
|---|-----|----------|---------|---------------------------|
| 1 | `cloneVm`, `snapshotVm` and `insertBrowserIso` return `void`: the `taskId` is lost | High | Yes (`cloneVm`) | Raw POST (`XoActions`) |
| 2 | `createVm` answers an object with `id: null`: the `taskId` is lost | High | Yes | Raw POST (`XoActions`) |
| 3 | `getTask` fails when the task `result` is not an object | High | Yes | Raw GET (`XoTaskWaiter`) |
| 4 | `getBackupLog` and `getBackupLogs` fail on nested `tasks` | High | Yes | Raw GET (`GetBackupLogs`, `RunBackupJob`) |
| 5 | `getBackupJobs` fails, and `getBackupJob` loses the settings | High | Yes | Raw GET (`ListBackupJobs`) |
| 6 | `openSseConnection()` returns `void`: no event streaming | High | Yes | Own SSE reader (`XoEventStream`) |
| 7 | Models drop the fields the spec does not declare | Medium | Yes | Raw GET (VM triggers, `ListPools`, `ListHosts`) |
| 8 | XenServer patches are read as XCP-ng ones | Medium | Yes | Raw GET (`GetMissingPatches`) |
| 9 | Collections are `anyOf` wrappers, and integers become `Double` | Medium | Yes | `XoItems` |
| 10 | A new `HttpClient` on every `getHttpClient()` call | Medium | Yes | One shared client (`XoApiClient`) |
| 11 | No default timeouts, and none per call | Medium | Yes (default) | Set on the client and on each raw call |
| 12 | The `Location` header is not in the spec | Low | No | Used only as a fallback |
| 13 | No mapping from REST API version to XO release | Medium | No | Minimum XO version documented by hand |
| 14 | The SDK is behind the REST API: template conversion and VM restore are missing | Feature request | No | None |
| 15 | Compatibility is tested only against the simulator | Medium | No | Tests on a stub and QA on a real XO |

The event stream, pool and host rows come with https://github.com/kestra-io/plugin-xcpng/pull/5

Fixed since the first review (2026-12-15): the Java SDK is published on Maven Central, and `0.2.0` is under the MIT license.

---

## 1. Some async actions return `void`, so the `taskId` is lost

The spec declares `202` with a `taskId` body for these actions, but also a `201` without a body. The generator picks the `201` and returns `void`:

- `POST /vms/{id}/actions/clone`: [swagger.json#L37982](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L37982), [VmsApi.java#L590](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/api/VmsApi.java#L590)
- `POST /vms/{id}/actions/snapshot`: [swagger.json#L37801](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L37801), [VmsApi.java#L7709](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/api/VmsApi.java#L7709)
- `POST /vms/{id}/actions/insert_browser_iso`: [swagger.json#L37890](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L37890), [VmsApi.java#L6544](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/api/VmsApi.java#L6544)

`cloneVmWithHttpInfo` does not help: `getData()` is `null`, and only the undocumented `Location` header is left (see #12). For comparison, `startVm` returns `CreateActionReturnTypeVoid` with the `taskId`.

**Impact:** callers cannot follow the task, nor get the id of the new VM or snapshot.
**Request:** return the `202` body, for example by giving `201` and `202` the same schema, and document what `201` returns.

## 2. `createVm` loses the `taskId`

- Spec: [swagger.json#L50546](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L50546). The body is only declared on `201`, with one example `{"taskId": …}` and one `{"id": …}`; `202` has no content.
- SDK: [PoolsApi.java#L804](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/api/PoolsApi.java#L804)

For a `202` with `{"taskId": "T1"}`, the returned `anyOf` wrapper holds a `CreateAclV2Privilege201Response` with `id: null`: the first variant wins, because unknown properties are ignored and `id` is not enforced.

**Impact:** the call succeeds but the task id is silently lost.
**Request:** declare the `202` body as `{"taskId"}` and the `201` body as `{"id"}`, and make `anyOf` matching check the required properties.

## 3. `getTask` fails when `result` is not an object

- Spec: `/tasks/{id}`, [swagger.json#L46646](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L46646). `result` is a `Record<string, unknown>`, generated as `Map<String, Object>`.
- XO also returns a plain value: the `result` of a VM creation, for example, can be the id of the new VM.

`getTask` then throws `MismatchedInputException: … no String-argument constructor/factory method to deserialize from String value`.

**Impact:** a task that succeeded looks like a failed call, for the very tasks whose result matters most.
**Request:** type `result` as any JSON value.

## 4. Backup logs cannot be deserialized

- `/backup-logs`: [swagger.json#L68055](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L68055)

With the nested `tasks` that XO writes for each VM and each remote, `getBackupLog` throws `MismatchedInputException` (it cannot build a `BrandedTask` from a string) and `getBackupLogs` throws `Failed deserialization for SendObjectsPartialUnbrandXoBackupLog: no match found`.

**Impact:** the result of a backup cannot be read with the SDK.
**Request:** describe the recursive `tasks` structure, with a free-form `result` and `data`.

## 5. Backup jobs cannot be listed

- `/backup-jobs`: [swagger.json#L68294](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L68294)

For a VM backup job, `getBackupJobs` with `fields` throws `Failed deserialization for SendObjectsPartialUnbrandAnyXoBackupJob: no match found`. `getBackupJob` succeeds on the same job, but the entries of `settings`, which XO keys by schedule id (or by `""` for the defaults), are dropped: every setting reads as `null`.

**Impact:** jobs cannot be listed, and a job read by id looks as if it had no settings.
**Request:** type `settings` as a map of settings, and fix the partial union.

## 6. No streaming for `/events`

- `openSseConnection()` returns `void`, and `openSseConnectionWithHttpInfo().getData()` is `null`: [EventsApi.java#L304](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/api/EventsApi.java#L304)
- The spec declares `200` without a content type, so nothing describes the stream: [swagger.json#L67037](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L67037)

What we had to find out on a real XO 6.11.0, and that deserves to be documented:

- `init` carries the connection id (`{"id": …}`) needed to subscribe, and `ping` comes every 30 seconds.
- `add` and `update` carry `$subscription` and the subscribed fields. An `update` is only sent when one of those fields changes.
- A VM made by `create_vm` gives no `add` on the `VM` collection, only an `update` once a subscribed field changes.
- When XO loses its connection to a pool, the objects of the pool leave its view, which cannot be told from a deletion by reading the stream alone.

**Impact:** consumers have to open the stream with a raw HTTP client and parse SSE by hand.
**Request:** document the contract (content type, events, payloads, ping interval, slow consumer limit), and ideally ship a small hand-written SSE helper.

## 7. Models drop undeclared fields

Unknown properties are ignored ([ApiClient.java#L201](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/ApiClient.java#L201)) and not kept: a VM returned with a field missing from the spec comes back without it, and without any warning. The Python SDK `0.2.0` now keeps them; the Java one does not.
The same setting hides mistakes in request bodies built from free-form maps, which is why the plugin converts them strictly (`XoStrictConversion`).

**Impact:** a caller that asks for a field by name can silently get nothing.
**Request:** keep undeclared properties in Java too (`additionalProperties`), as in Python.

## 8. XenServer patches are read as XCP-ng ones

- `/pools/{id}/missing_patches`: [swagger.json#L53162](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/swagger.json#L53162), [PoolsApi.java#L1927](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/api/PoolsApi.java#L1927)

The response is `anyOf` a list of `XcpPatches` or a list of `XsPatches`. XCP-ng patches are read correctly, but XenServer ones also become `XcpPatches`, so `id`, `guidances`, `date`, `conflicts` and `requirements` are lost.

**Request:** check the required properties when matching `anyOf` (same cause as #2), or add a discriminator.

## 9. Collections are `anyOf` wrappers

- `getVms`, like every collection, returns a wrapper whose content depends on `fields` and `ndjson`: a list of hrefs, a list of partial objects, or a raw string. Without `fields`, XO returns only hrefs, so each object needs one more call.
- `ndjson=true` cannot be streamed.
- Numbers are declared as `double`: 2 CPUs read as `2.0`, and a memory size as `2.147483648E9`.

**Impact:** every caller needs its own unwrapping and number clean-up code.
**Request:** typed methods for the `fields` case, a streaming variant for `ndjson`, and integer types where the values are integers.

## 10. A new `HttpClient` on every call to `getHttpClient()`

`getHttpClient()` returns `builder.build()`: [ApiClient.java#L248](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/ApiClient.java#L248). Each `*Api` instance therefore gets its own client, with its own threads and connection pool, that nothing closes.

**Request:** build it once and share it, and make `ApiClient` closeable.

## 11. Timeouts and the long-poll on `GET /tasks/{id}?wait=true`

- `readTimeout` and `connectTimeout` are `null` by default, so there is no timeout: [ApiClient.java#L174](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/ApiClient.java#L174)
- The read timeout is set per client, not per call: [ApiClient.java#L444](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/ApiClient.java#L444)
- The spec gives no bound on how long `wait=true` holds the request: [TasksApi.java#L1638](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/sdk/java/src/main/java/tech/vates/xenorchestra/client/api/TasksApi.java#L1638)

**Impact:** a hung XO, or a long task such as `rolling_update`, can block the calling thread for ever.
**Request:** document the bound (or add a `timeout` parameter), set sensible defaults, and allow a timeout per call.

## 12. The `Location` header is not documented

Async actions answer with `Location: /rest/v0/tasks/<id>`, but no response in the spec declares a header.

**Impact:** clients that rely on it, which #1 makes necessary, depend on behaviour no contract guarantees.
**Request:** document it on the `202` responses.

## 13. No mapping from REST API version to XO release

The SDK only states the API version (`0.43.1`). We had to work out by hand that it ships with XO 6.11.0.

**Impact:** integrators cannot easily state a minimum XO version, or explain a `404` on an older one.
**Request:** a compatibility table (rest-api version, XO release, SDK version).

## 14. The SDK is behind the REST API

Two endpoints we asked for now exist on the default branch of Xen Orchestra (rest-api `0.45.1`, commit `0e89513`), but not in the SDK, still generated from `0.43.1`:

- `POST /vms/{id}/actions/convert_to_template`: [vm.controller.mts](https://github.com/vatesfr/xen-orchestra/blob/0e895136a9028275ab18e9b461548bc40dfdf8e8/@xen-orchestra/rest-api/src/vms/vm.controller.mts)
- `POST /backup-archives/{id}/actions/restore_vm`: [backup-archive.controller.mts](https://github.com/vatesfr/xen-orchestra/blob/0e895136a9028275ab18e9b461548bc40dfdf8e8/@xen-orchestra/rest-api/src/backup-archives/backup-archive.controller.mts)

We found no endpoint to turn a template back into a VM.

**Request:** regenerate the SDK from the current spec, and add the reverse conversion if it is planned.

## 15. Compatibility is tested only against the simulator

- The suites run against `xo-api-sim`, and the tests README does not plan one against a real XO: [tests/README.md](https://github.com/vatesfr/xenorchestra-generated-sdk/blob/00e661621dcf82db2709367deda3505a2c642e39/tests/README.md)

**Impact:** #1 to #6 are the kind of gaps those suites do not cover: the listed scenarios include no clone, `create_vm` response, backup log, backup job or event stream.
**Request:** add fixtures for these payloads, taken from a real XO.
