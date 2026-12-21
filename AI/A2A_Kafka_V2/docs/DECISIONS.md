# Phase 0 — Locked design decisions (a2a-kafka-v2)

Status: **locked for v2 experiment** unless revised in the decision log below.
Each decision says what it is, why, and what it deliberately leaves out.

## D1. Custom binding identifier (AgentInterface.protocolBinding)

`urn:example:a2a-binding:kafka:v2-experimental`

- A2A §5.8 identifies custom bindings by URI. There is no registered Kafka binding.
- `example` is a placeholder. Change it before any public release.
- The `-experimental` suffix is intentional: this is not a governed binding.

## D2. AgentInterface.url format

`kafka://<bootstrap-list>/<agent-topic-prefix>`

- Example: `kafka://localhost:9092/a2a.weather-agent`
- `<bootstrap-list>` is a comma-separated list of `host:port`.
- `<agent-topic-prefix>` is the only path segment. It is the namespace for all topics for one agent.
- Query parameters are not used in v2.

## D3. Topic layout (per agent)

| Topic | Key | Retention | Purpose |
|---|---|---|---|
| `<prefix>.requests` | taskId, or requestId when no task yet | 7 d | Client to server requests (all operations) |
| `<prefix>.replies.<clientId>` | correlationId | 1 h | Server to one client: responses, stream events, errors, end markers |
| `<prefix>.updates` | taskId | 7 d, compacted not used | Audit log: every task event the server emits, for replay and observers |
| `<prefix>.agent-cards` | agent id | compacted | Published AgentCard |

- Per-client reply topics (not a shared reply topic) are chosen so each client reads only its own responses without filtering.
- Cost: topic proliferation. Reply topics are created by the client via AdminClient. Clients need topic-create ACLs (documented in the spec).

## D4. Headers (all records)

| Header | Required | Values |
|---|---|---|
| `a2a-kafka-correlation-id` | yes | UUID per request; echoed by every reply for that request |
| `a2a-kafka-kind` | yes | `request`, `response`, `event`, `error`, `end` |
| `a2a-kafka-method` | request only | A2A v1.0 operation name, e.g. `SendMessage`, `GetTask` |
| `a2a-kafka-reply-topic` | request only | Full name of the client's reply topic |
| `a2a-kafka-event-type` | event only | `Task`, `Message`, `TaskStatusUpdateEvent`, `TaskArtifactUpdateEvent` |
| `a2a-kafka-tenant` | optional | Tenant from AgentInterface.tenant, if set |
| `a2a-kafka-protocol-version` | yes | `1.0` |

Service parameters from §8 map to `a2a-*` headers. v2 only forwards `a2a-protocol-version` and `a2a-tenant`.

## D5. Message value encoding

- UTF-8 JSON produced and consumed by the a2a-java SDK's own `JsonUtil` (Gson, from `jsonrpc-common`).
- This is the SDK's JSON, not strict ProtoJSON. Field and enum naming must be verified against the spec in Gate 1. Any gap goes in the Deviations table.

## D6. Operations in scope for v2

All seven core v1.0 operations are in scope:

- `SendMessage`: request, then one `response`, then `end`
- `SendStreamingMessage`: request, then `event` records, then `end`
- `GetTask`, `ListTasks`, `CancelTask`: request, then one `response` or `error`
- `SubscribeToTask`: request, then `event` records from the live stream, then `end` when terminal
- `GetExtendedAgentCard`: request, then one `response`

Out of scope for v2 (returns `UnsupportedOperationError`, documented as a deviation):

- Push-notification config operations. The SPI signatures exist, but v2 does not implement them.

## D7. Server state model

- **Single agent instance per topic prefix.** One DefaultRequestHandler with in-memory TaskStore, QueueManager, and push store.
- Multiple server instances sharing one prefix are a non-goal. Task state lives in memory, so a second consumer would break ownership.
- This matches the POC's own limit and is a known gap. Durable task store and task ownership across replicas are the v3 topic.

## D8. Timeouts and failure

- Client request timeout: 30 s default, configurable.
- Streaming idle timeout: 60 s default. No terminal event and no heartbeat means the client surfaces an error to the `Consumer<Throwable>`.
- Errors map to A2A error codes (§5.4, -32001 to -32009) inside an `error` record. The transport does not invent its own error vocabulary.

## D9. Java and dependency versions

- Java source/target: 17 (same floor as a2a-java 1.x; tested on JDK 26).
- A2A specification: v1.0.1 (latest released 1.0.x spec).
- a2a-java: 1.6.0.Final (latest released SDK), all artifacts.
- kafka-clients: 4.0.0 (matches the local Kafka 4.0.0 KRaft broker at `localhost:9092`).
- JUnit 5 for tests. No Quarkus or Spring. Everything runs in-process.

## D10. Baseline for equivalence tests (Gate 4)

- Baseline is the in-process `DefaultRequestHandler` called directly, not a JSON-RPC Quarkus server.
- Reason: a Quarkus baseline adds weeks of wiring for little gain on the transport question.
- Gap: this does not prove the JSON-RPC wire behaviour is identical. The spec's §10 interop plan covers that later.

## D11. Out of scope for v2

- Multi-instance agents and partition assignment
- Authentication and authorization on topics (spec documents the options, does not implement them)
- Exactly-once semantics (transactions are not used; at-least-once with idempotent reply keys)
- Schema registry
- Python and JS clients (Phase 5 is optional)

## Decision log

| Date | Decision | Notes |
|---|---|---|
| 2026-12-21 | D1 to D11 locked | Phase 0 of the plan |
