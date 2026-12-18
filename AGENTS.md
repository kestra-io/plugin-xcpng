# Kestra XCP-ng Plugin

## What

- Manages XCP-ng virtual machines through Xen Orchestra (XO) and its REST API (`/rest/v0`), in the `io.kestra.plugin.xcpng` package tree.
- Sub packages: `vm` (list, get, create, clone, update, delete, power actions, migrate), `snapshot` (create, list, delete, revert), `template` (list, delete) and `task` (wait for or abort an XO task).
- Requires Kestra 2.0.0 or later (Java 25), because the XO SDK ships Java 25 bytecode.

## Why

- Teams leaving VMware for XCP-ng lose their VM provisioning workflows and XO ships no workflow engine. This plugin lets a flow create, snapshot, migrate and delete VMs and wait for the XO tasks, next to approvals and calls to other systems.

## How

### Architecture

Single-module plugin. Source packages under `io.kestra.plugin`:

- `xcpng`: connection, client factory, task waiting and base classes (no task or trigger lives in the root package).
- `xcpng.vm`, `xcpng.snapshot`, `xcpng.template`, `xcpng.task`: the tasks.

The client is the official generated SDK `tech.vates:xenorchestra-generated-sdk` (package `tech.vates.xenorchestra.client`). Jackson is excluded from the SDK dependency because Kestra core provides it. The SDK types clone and snapshot as `void`, drops the 202 body, and mis-deserializes the `create_vm` answer, so `XoActions` posts those actions over the SDK's own HTTP client and reads the XO task id from the `{"taskId"}` body first, with the `Location` header as a fallback. `XoTaskWaiter` also reads tasks as raw JSON, because the task `result` can be an object or a plain id.

Credentials: `token` (preferred) or `username` with `password`, never both. `insecure: true` installs a trust-all `SSLContext` on that task's HTTP client only.

### Key Plugin Classes

- `io.kestra.plugin.xcpng.AbstractXoTask`: connection properties (`url`, `token`, `username`, `password`, `insecure`).
- `io.kestra.plugin.xcpng.AbstractXoAsyncTask`: adds `waitForCompletion` and `waitTimeout`, and aborts the XO task on `kill()`.
- `io.kestra.plugin.xcpng.AbstractXoList`: `fields`, `filter`, `limit` and `fetchType` for the `List*` tasks.
- `io.kestra.plugin.xcpng.XoActions`: raw POST and GET helpers (task id from body, then `Location`).
- `io.kestra.plugin.xcpng.XoTaskWaiter`: long-polls `GET /tasks/{id}?wait=true`.
- `io.kestra.plugin.xcpng.XoConnection` / `XoClientFactory`: validate the properties and build the SDK client.
- `io.kestra.plugin.xcpng.XoErrors`: maps SDK exceptions to actionable messages.
- `io.kestra.plugin.xcpng.vm.*`, `snapshot.*`, `template.*`, `task.WaitForTask`, `task.AbortTask`: the tasks.

### Project Structure

```
plugin-xcpng/
├── src/main/java/io/kestra/plugin/xcpng/        helpers and base classes
│   ├── vm/ snapshot/ template/ task/            tasks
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
- Tasks stay stateless: build the SDK client in `run()`, keep nothing between runs.

## References

- https://kestra.io/docs/plugin-developer-guide
- https://kestra.io/docs/plugin-developer-guide/contribution-guidelines

## Agents

This is a Kestra plugin repository (`plugin-` prefix). Delegate coding tasks to the `kestra-plugins:developer` agent.
