# A2A over Apache Kafka: binding specification v0.2 (experimental)

Status: **Draft, experimental.** Not a governed A2A binding.
Date: 2026-12-21
Supersedes: `docs/kafka/a2a-kafka-binding-spec-v0.1.md` in the scaling-agent-systems repo (2026-12-07)
Targets: A2A protocol v1.0.1 (and `a2a-java` 1.6.0.Final). Assumes the custom-binding guidance in A2A §5.8 and §12.

The key words MUST, MUST NOT, SHOULD, SHOULD NOT, and MAY are used as described in RFC 2119.

---

## 1. Scope and conformance

1.1 This document defines a custom A2A protocol binding that carries A2A operations over Apache Kafka.

1.2 An implementation is **conformant** if it passes every test in §12 at Gate 1 and Gate 4.

1.3 Deviations from A2A §12 are allowed only when listed in §11. Any deviation not listed is a conformance failure.

1.4 This binding is **not** an A2A governed binding. Its identifier (§3.1) is experimental.

---

## 2. Terminology

- **Agent**: the server side. Consumes requests from Kafka and runs an A2A `AgentExecutor`.
- **Client**: the caller side. Produces requests and reads replies.
- **Agent topic prefix** (`<prefix>`): the namespace for one agent's topics.
- **Client ID** (`<clientId>`): a unique identifier chosen by the client at startup (UUID recommended).
- **Correlation ID**: a UUID chosen per request. All replies carry it.

---

## 3. Binding identity and AgentInterface

3.1 The binding identifier MUST be `urn:example:a2a-binding:kafka:v2-experimental`.

3.2 An AgentCard that offers this binding MUST include an `AgentInterface` with:

- `protocolBinding` = the identifier above
- `url` = `kafka://<bootstrap-list>/<prefix>`
- `protocolVersion` = `1.0`
- `tenant` optional

3.3 `<bootstrap-list>` is one or more `host:port` entries separated by commas. The client MUST accept at least one entry.

3.4 `<prefix>` MUST be a non-empty string of characters from `[A-Za-z0-9._-]`. It MUST NOT contain `/`.

3.5 `supportedInterfaces` ordering follows A2A §5.8. A client that prefers Kafka MUST place this interface first.

---

## 4. Topics

For an agent with prefix `P`:

| Topic | Key | Written by | Read by | Retention |
|---|---|---|---|---|
| `P.requests` | taskId, or correlationId if no task yet | client | agent | 7 d |
| `P.replies.<clientId>` | correlationId | agent | that client only | 1 h |
| `P.updates` | taskId | agent | observers, audit | 7 d |
| `P.agent-cards` | agent name | agent | discovery | compacted |

4.1 The agent MUST create `P.requests`, `P.updates`, and `P.agent-cards` if missing.

4.2 The client MUST create `P.replies.<clientId>` if missing, before sending its first request. The reply topic MUST have one partition and the retention in the table.

4.3 Records on `P.requests` MUST be keyed as described above. Records MUST NOT be keyed by clientId.

4.4 `P.updates` is an audit log. Consumers MUST NOT use it to deliver replies to a client, because replies go to `P.replies.<clientId>` (§6.3).

---

## 5. Headers and value encoding

5.1 Every record MUST carry the headers in the table. Values are UTF-8 strings.

| Header | Presence | Values |
|---|---|---|
| `a2a-kafka-correlation-id` | MUST | UUID string |
| `a2a-kafka-kind` | MUST | `request`, `response`, `event`, `error`, `end` |
| `a2a-kafka-method` | MUST on `request` | A2A operation name (§6) |
| `a2a-kafka-reply-topic` | MUST on `request` | Full name of the client reply topic |
| `a2a-kafka-event-type` | MUST on `event` | `Task`, `Message`, `TaskStatusUpdateEvent`, `TaskArtifactUpdateEvent` |
| `a2a-kafka-protocol-version` | MUST | `1.0` |
| `a2a-tenant` | MAY | Tenant string (§9) |

5.2 Record values MUST be UTF-8 JSON.

5.3 JSON MUST use A2A field names in lowerCamelCase, as in the A2A v1.0 JSON. Timestamps MUST be ISO 8601 UTC. Binary data MUST be base64.

5.4 Enum values MUST use the A2A v1.0 string form, e.g. `TASK_STATE_COMPLETED`.

5.5 `end` and `request` records MAY have an empty value. `error` records MUST carry the error object from §8.

5.6 Known gap: v2 uses the a2a-java SDK's JSON serializer. It has not been proven byte-identical to ProtoJSON. Gate 1 checks field names, enums, and timestamps. Any gap is listed in §11.

---

## 6. Operations

### 6.1 Mapping

| A2A operation | `a2a-kafka-method` | Reply pattern |
|---|---|---|
| SendMessage | `SendMessage` | one `response`, then `end` |
| SendStreamingMessage | `SendStreamingMessage` | zero or more `event`, then `end` |
| GetTask | `GetTask` | one `response` or `error` |
| ListTasks | `ListTasks` | one `response` or `error` |
| CancelTask | `CancelTask` | one `response` or `error` |
| SubscribeToTask | `SubscribeToTask` | `event` records, then `end` when terminal or cancelled |
| GetExtendedAgentCard | `GetExtendedAgentCard` | one `response` or `error` |

6.2 Push-notification config operations are **not supported** in v2 (see §11).

6.3 All replies MUST go to the request's `a2a-kafka-reply-topic`, not to `P.updates`.

6.4 The request value is the JSON of the A2A params object for that operation (for example `MessageSendParams`).

### 6.5 Request ordering

A client MUST send requests for the same task in order. Keying by taskId gives per-task ordering within the partition. A client MUST NOT assume ordering across tasks.

---

## 7. Streaming and termination

7.1 For `SendStreamingMessage` and `SubscribeToTask`, the agent MUST emit one `event` per A2A `StreamingEventKind`. Each event MUST carry the request's correlation ID and the matching `a2a-kafka-event-type`.

7.2 The stream MUST end with an `end` record carrying the same correlation ID. The client MUST treat `end` as stream completion.

7.3 A stream MUST end when:

- the task reaches a terminal state (`TASK_STATE_COMPLETED`, `TASK_STATE_FAILED`, `TASK_STATE_CANCELED`, `TASK_STATE_REJECTED`), or
- the agent closes the subscription, or
- the agent emits an `error` record, after which it MUST still emit `end`.

7.4 Order of events within one correlation ID MUST match the order the agent produced them. The agent MUST NOT reorder events within a single reply topic partition.

7.5 Reconnect: v2 does not support resuming a stream from an offset. A client that loses its stream MUST call `SubscribeToTask` again. This is a deviation (§11).

7.6 Idle timeout: a client SHOULD time out after 60 s without any record. It MUST then report an error to its error consumer.

---

## 8. Errors

8.1 Errors use the A2A error object and codes (A2A §5.4). The `error` record value MUST be:

```json
{
  "code": -32001,
  "message": "Task not found",
  "data": null
}
```

8.2 Error codes MUST match A2A §5.4 (-32001 to -32009, plus the standard JSON-RPC codes where they apply).

8.3 A transport-level failure (for example, Kafka unavailable or a reply timeout) is a client-side error. It is NOT encoded as an `error` record, because no reply was received.

8.4 Malformed requests (bad JSON, missing headers) MUST produce an `error` record with code `-32700` (parse) or `-32600` (invalid request), when the reply topic is known. If the reply topic is unknown, the agent MUST log and skip.

---

## 9. Service parameters

9.1 A2A service parameters map to headers with an `a2a-` prefix, per A2A §8.

9.2 v2 forwards only `a2a-protocol-version` and `a2a-tenant`. Other parameters are ignored and this is a deviation (§11).

---

## 10. Security (documented, not implemented in v2)

10.1 Kafka client authentication SHOULD use SASL/SCRAM or mTLS. v2 tests use plaintext localhost only.

10.2 Topic ACLs SHOULD allow:

- clients to write `P.requests` and create/read `P.replies.<their-id>`
- agents to read `P.requests` and write `P.replies.*`, `P.updates`, `P.agent-cards`

10.3 Authorization options for reply topics (open question, see §13):

- **A.** Reply topic names include an unguessable clientId. Simple, weak.
- **B.** Agent checks the authenticated Kafka principal against the clientId in the request. Stronger, needs principal mapping.
- **C.** Per-principal reply topics with ACLs. Strongest, most topic churn.

v2 implements option A only.

10.4 Anyone with read access to `P.updates` can read every task's events. Topic-level read access MUST be restricted to trusted observers.

---

## 11. Deviations from A2A §12 and this spec

| # | Area | Deviation | Reason | Planned |
|---|---|---|---|---|
| X1 | Push-notification config ops | Not supported; return `UnsupportedOperationError` | Scope of v2 | v3 |
| X2 | Stream reconnect | No offset resume; client re-subscribes | Simplicity | v3 |
| X3 | Service params | Only `a2a-protocol-version` and `a2a-tenant` forwarded | Scope | v3 |
| X4 | JSON | a2a-java SDK JSON, not verified ProtoJSON | Reuse SDK serializer | Gate 1 check |
| X5 | Multi-instance agent | Not supported; single agent per prefix | In-memory task state | v3 |
| X6 | Delivery | At-least-once; no transactions | Simplicity | v3 |
| X7 | Authentication | Not implemented (§10) | Local experiment | v3 |

---

## 12. Conformance and test plan

| Gate | Test | Where |
|---|---|---|
| G1 spec | Field names, enums, timestamps, base64, headers present, error codes | `a2a-kafka-binding/src/test` |
| G2 SDK plugin | a2a-java `Client` using the Kafka `ClientTransport` | `a2a-kafka-binding/src/test` |
| G3 negotiation | AgentCard with JSON-RPC then Kafka; client picks the first it supports; fallback when Kafka is down | Phase 3 |
| G4 equivalence | Same inputs through Kafka and through in-process `DefaultRequestHandler`; results and event sequences match | `a2a-kafka-binding/src/test` |
| G5 optional | a2a-python v1.0 client interop | Phase 5 |

12.1 Gate 4 compares the **semantic** result (task state, artifacts, event order), not byte-level JSON.

---

## 13. Open questions

1. Wire model: per-client reply topics (chosen, §4) vs one shared reply topic with consumer-side filtering. Revisit if topic count becomes a problem.
2. `url` format: `kafka://` with bootstrap list vs the A2A-standard `https` endpoint pointing at a discovery proxy.
3. Task ownership across replicas (out of scope for v2).
4. Authorization scoping options A/B/C (§10.3).
5. Filtering cost for `SubscribeToTask` on a shared updates topic.
6. Whether `P.updates` should be compacted by taskId instead of time-retained.

---

## 14. Decision log

| Date | Change |
|---|---|
| 2026-12-07 | v0.1 draft |
| 2026-12-21 | v0.2: RFC 2119 language; locked decisions D1 to D11 from `docs/DECISIONS.md`; explicit deviations table; error and streaming rules; test plan |
