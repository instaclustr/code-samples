# A2A over Apache Kafka: experimental binding v2

An experimental custom A2A protocol binding that carries A2A v1.0 operations over Apache Kafka. It is built on the official `a2a-java` SDK, so an existing Java A2A client can use it through the normal `Client` API.

> **Status: experimental, single-instance prototype.** It passes its own test suite against a live Kafka broker. It is not load-tested, not secured, and not ready for production. See [Known limitations](#known-limitations-and-deviations).

| Item | Version |
|---|---|
| A2A specification | v1.0.1 |
| `a2a-java` SDK | 1.6.0.Final |
| Apache Kafka (client and test broker) | 4.0.0 (KRaft) |
| Java | 17 source/target, tested on JDK 26 |
| Custom binding URI | `urn:example:a2a-binding:kafka:v2-experimental` |

---

## Contents

1. [Why this exists](#why-this-exists)
2. [What is built](#what-is-built)
3. [Project layout](#project-layout)
4. [Running the tests](#running-the-tests)
5. [Design](#design)
6. [How A2A patterns map to Kafka](#how-a2a-patterns-map-to-kafka)
7. [Kafka usage by pattern](#kafka-usage-by-pattern)
8. [AgentCards](#agentcards)
9. [Testing: what is covered and what is not](#testing-what-is-covered-and-what-is-not)
10. [Comparison with the original POC](#comparison-with-the-original-poc)
11. [Performance, scalability and durability vs default A2A](#performance-scalability-and-durability-vs-default-a2a)
12. [Best of both: HTTP JSON-RPC and Kafka on one agent](#best-of-both-http-json-rpc-and-kafka-on-one-agent)
13. [Known limitations and deviations](#known-limitations-and-deviations)
14. [Roadmap](#roadmap)

---

## Why this exists

The original POC ([`instaclustr/code-samples/AI/A2A/a2a-kafka`](https://github.com/instaclustr/code-samples/tree/main/AI/A2A/a2a-kafka)) used hand-rolled, pre-1.0 message shapes (`message/send`) and no A2A SDK. Milen Kovachev's point was that A2A 1.0 now has the extension points (custom `AgentInterface.protocolBinding`, pluggable client transports) to make a Kafka binding possible with a compliant client. This project tests that claim against the current SDK rather than the old envelopes.

---

## What is built

- **Binding spec v0.2** (`docs/a2a-kafka-binding-spec-v0.2.md`): RFC 2119 language, topic layout, header rules, streaming and termination rules, error mapping, and a deviations table (§11).
- **Locked design decisions** (`docs/DECISIONS.md`, D1–D11): binding URI, endpoint URL format, topic naming, server state model, timeouts, and scope.
- **Client transport**: `KafkaTransport` implements the `ClientTransport` SPI. `KafkaTransportProvider` is registered through `META-INF/services`, so `Client.builder(card).withTransport(KafkaTransport.class, ...)` works with no SDK changes.
- **Server adapter**: `KafkaAgentServer` consumes requests, dispatches them into a `RequestHandler` (`DefaultRequestHandler`), writes replies, publishes the AgentCard, and mirrors task events to an audit topic.
- **Protocol helpers**: endpoint URL parsing, header encoding, JSON codec (wraps the SDK's `JsonUtil`), topic creation.

All seven core A2A v1.0 operations are implemented. Push-notification config operations are intentionally not supported and return `UnsupportedOperationError` (deviation X1).

---

## Project layout

```
a2a-kafka-v2/
├── README.md                          ← this file
├── docs/
│   ├── DECISIONS.md                   ← locked design decisions D1–D11
│   └── a2a-kafka-binding-spec-v0.2.md ← binding specification
└── a2a-kafka-binding/
    ├── pom.xml
    ├── src/main/java/org/example/a2akafka/
    │   ├── protocol/   KafkaBindingConstants, KafkaEndpoint, KafkaHeaders,
    │   │               KafkaCodec, KafkaTopicAdmin
    │   ├── client/     KafkaTransport, KafkaTransportProvider,
    │   │               KafkaTransportConfig, KafkaTransportConfigBuilder
    │   └── server/     KafkaAgentServer
    ├── src/main/resources/META-INF/services/
    │   └── org.a2aproject.sdk.client.transport.spi.ClientTransportProvider
    └── src/test/java/org/example/a2akafka/
        ├── Gate1SpecComplianceTest.java
        ├── Gate2And3And4KafkaIntegrationTest.java
        └── TestCountdownAgentExecutor.java   ← test AgentExecutor and handler wiring
```

### Code size

Physical line counts from `wc -l` at the end of the first build (excludes `target/` and `.git/`). Blank lines and comments are included, so these are not logic counts.

| Language / type | Files | Lines | Contents |
|---|---|---|---|
| Java, main | 9 | 1,449 | Client transport, server adapter, protocol helpers |
| Java, test | 4 | 753 | Three test classes and a test `AgentExecutor` |
| Markdown | 5 | 1,101 | README, binding spec, decisions, critique, TODO |
| XML | 1 | 90 | `pom.xml` |
| ServiceLoader registration | 1 | 1 | `META-INF/services` provider entry |

Java totals 2,202 lines. Across all files, excluding build output, the total is 3,394 lines. The largest Java files are `KafkaTransport.java` (538), `Gate2And3And4KafkaIntegrationTest.java` (483), and `KafkaAgentServer.java` (416).

---

## Running the tests

The integration tests need a Kafka broker. By default they use `localhost:9092`.

```bash
cd a2a-kafka-binding
mvn test                                  # uses localhost:9092
mvn test -Dkafka.bootstrap=host:port      # uses another broker
```

Each integration test creates its own random topic prefix, so runs do not interfere with each other. Topics are created by the test and are not deleted afterwards.

Last run: **9 tests, 0 failures, 0 errors**.

---

## Design

### Topics

For an agent with topic prefix `P`:

| Topic | Key | Written by | Read by | Retention |
|---|---|---|---|---|
| `P.requests` | `taskId`, or `correlationId` when there is no task yet | client | agent | 7 days |
| `P.replies.<clientId>` | `correlationId` | agent | that client only | 1 hour |
| `P.updates` | `taskId` | agent | observers and audit tools | 7 days |
| `P.agent-cards` | agent name | agent | discovery | compacted |

Per-client reply topics mean each client reads only its own replies, with no filtering. The cost is topic count: one reply topic per client, created by the client on startup.

### Endpoint URL

```
kafka://<bootstrap-list>/<agent-topic-prefix>
kafka://localhost:9092/a2a.weather-agent
kafka://b1:9092,b2:9092/agent_01
```

The prefix may contain only `[A-Za-z0-9._-]`. Query parameters are rejected.

### Record headers

| Header | Used on | Values |
|---|---|---|
| `a2a-kafka-correlation-id` | all records | UUID per request, echoed on every reply |
| `a2a-kafka-kind` | all records | `request`, `response`, `event`, `error`, `end` |
| `a2a-kafka-method` | requests | A2A operation name, e.g. `SendMessage` |
| `a2a-kafka-reply-topic` | requests | the client's reply topic |
| `a2a-kafka-event-type` | events, and task responses | `Task`, `Message`, `TaskStatusUpdateEvent`, `TaskArtifactUpdateEvent` |
| `a2a-kafka-protocol-version` | all records | `1.0` |
| `a2a-tenant` | requests, when set | tenant string |

### Payloads

Values are UTF-8 JSON, produced and parsed by the SDK's `JsonUtil`. Field names are lowerCamelCase and enums use the v1.0 strings (for example `TASK_STATE_COMPLETED`). Timestamps are ISO 8601 UTC. Errors are A2A error objects with the codes from A2A §5.4.

Whether this matches ProtoJSON byte-for-byte is not verified. Gate 1 checks field names, enum values, and timestamps, not byte equality.

---

## How A2A patterns map to Kafka

| A2A operation | Kafka flow |
|---|---|
| `SendMessage` | Request on `P.requests`. Server returns one `response` and an `end` marker on the reply topic. |
| `SendStreamingMessage` | Request on `P.requests`. Server sends one `event` per streaming event, then `end`. The client times out after 60 s with no traffic. |
| `GetTask`, `ListTasks`, `CancelTask` | Request, then one `response` or `error`. |
| `SubscribeToTask` | Request, then `event`s for the live task, then `end` when the task is terminal or cancelled. |
| `GetExtendedAgentCard` | Request, then the extended card as a `response`. Returns `ExtendedAgentCardNotConfiguredError` if the server has none. |
| Push notification config (4 ops) | Not supported. Returns `UnsupportedOperationError`. |

Every task event the server emits is also written to `P.updates`, keyed by `taskId`. Audit and replay tools can read that topic without touching the agent or the reply path.

### Streaming and termination

A stream ends with an `end` record carrying the request's correlation ID. An `error` record is followed by `end`. A stream also ends when the task reaches a terminal state. The client treats `end` as completion.

---

## Kafka usage by pattern

Here is how the prototype uses Kafka for each pattern. Notifications are the exception: we did not build them.

### Overview

```mermaid
flowchart LR
  C["A2A Client via KafkaTransport"]
  S["KafkaAgentServer"]
  AC[("P.agent-cards (compacted)")]
  RQ[("P.requests")]
  RP[("P.replies.clientId")]
  UP[("P.updates (audit log)")]
  W["Webhook receivers"]
  S -->|"publish AgentCard"| AC
  C -->|"request"| RQ
  RQ -->|"consume"| S
  S -->|"response, event, end, error"| RP
  RP -->|"consume"| C
  S -->|"audit copy"| UP
  UP -.->|"not built"| W
```

### 1. AgentCard

```mermaid
sequenceDiagram
  participant S as KafkaAgentServer
  participant AC as P.agent-cards
  participant C as Client
  S->>AC: produce AgentCard (key = agent name)
  Note over C: Card supplied in code, as in the tests
  C--xAC: consume card (not built)
```

- **Publish:** when `KafkaAgentServer.start()` runs, it writes the AgentCard as JSON to `<prefix>.agent-cards`. The key is the agent name, and the topic is compacted, so the latest card per agent is kept.
- **Consume:** nothing reads this topic. The client is given the card in code, as the tests do. A Kafka-side card resolver is not built.
- **Advertising:** the card's `supportedInterfaces` lists the binding URI `urn:example:a2a-binding:kafka:v2-experimental` with the endpoint `kafka://<bootstrap>/<prefix>`.

### 2. Request/response (`SendMessage`, `GetTask`, `ListTasks`, `CancelTask`, `GetExtendedAgentCard`)

```mermaid
sequenceDiagram
  participant C as Client KafkaTransport
  participant RQ as P.requests
  participant S as KafkaAgentServer
  participant RH as RequestHandler
  participant RP as P.replies.clientId
  C->>RQ: request (key = taskId or correlationId)
  Note over C,RQ: headers: correlation-id, method, reply-topic
  RQ->>S: consume
  S->>RH: onMessageSend, onGetTask, and so on
  alt SendMessage succeeds
    RH-->>S: Task or Message
    S->>RP: response (key = correlation-id)
    S->>RP: end
  else GetTask, ListTasks, CancelTask, GetExtendedAgentCard succeed
    RH-->>S: result
    S->>RP: response only, no end
  else any failure
    RH-->>S: A2AError
    S->>RP: error (A2A code), no end
  end
  RP->>C: background consumer completes CompletableFuture
```

- **Request:** the client produces to `<prefix>.requests`. The key is the `taskId` when there is one, otherwise the correlation ID. Headers carry the correlation ID, the method name, and the client's reply topic.
- **Reply:** each client has its own reply topic, `<prefix>.replies.<clientId>`. The server writes one `response` record there, keyed by correlation ID. Only `SendMessage` also writes an `end` record. A failed unary call writes an `error` record and no `end`.
- **Matching:** a background consumer on the reply topic completes a `CompletableFuture` for each correlation ID. Errors come back as `error` records carrying A2A error codes.

### 3. Streaming (`SendStreamingMessage`, `SubscribeToTask`)

```mermaid
sequenceDiagram
  participant C as Client
  participant RQ as P.requests
  participant S as KafkaAgentServer
  participant RP as P.replies.clientId
  participant UP as P.updates
  C->>RQ: SendStreamingMessage or SubscribeToTask
  RQ->>S: consume
  loop each event from the handler publisher
    S->>RP: event (a2a-kafka-event-type header)
    S->>UP: audit copy (key = taskId)
    RP->>C: deliver to stream callback
  end
  alt publisher completes
    S->>RP: end
  else publisher fails
    S->>RP: error
    S->>RP: end
  end
  Note over C: No record for 60 s, client fails the stream
```

- **Events:** the server subscribes to the handler's publisher and writes each event (`Task`, status update, or artifact update) to the client's reply topic as an `event` record, with an `a2a-kafka-event-type` header.
- **Termination:** the stream ends with an `end` record. An `error` record is followed by `end`.
- **Timeout:** the client gives up if it hears nothing for 60 seconds.
- **Audit copy:** every event is also written to `<prefix>.updates`, keyed by task ID. This is a log for auditing and replay. Clients do not read from it for replies.

### 4. Notification (push notifications)

```mermaid
sequenceDiagram
  participant C as Client
  participant S as KafkaAgentServer
  participant UP as P.updates
  participant W as Webhook receiver
  C->>S: CreateTaskPushNotificationConfig
  S-->>C: UnsupportedOperationError (X1)
  S->>UP: audit copy of task event
  UP--xW: not built, nothing delivered to webhooks
```

- **Not built.** The four push-config operations (create, get, list, delete) return `UnsupportedOperationError`. The server runs with push notifications disabled and a no-op sender. This is deviation X1 in the spec.
- **The nearest thing is `<prefix>.updates`**, but it is not a notification mechanism. It is a log that other services can read. Nothing is delivered to a client's webhook or topic on a task update.

If push is needed, a reasonable design would be a server-side consumer of `<prefix>.updates` that calls each registered webhook. That is a v3 item, and nothing has been built or tested for it.

## AgentCards

- **Publishing.** When `KafkaAgentServer` starts, it writes the AgentCard as JSON to `P.agent-cards`, keyed by agent name. The topic is compacted, so the latest card per agent is kept.
- **Advertising the binding.** The card lists the Kafka binding as one of its `supportedInterfaces`, with `protocolBinding` set to the binding URI, `url` set to the `kafka://` endpoint, and `protocolVersion` set to `1.0`. A card can list several interfaces, in preference order.
- **Extended card.** `GetExtendedAgentCard` returns the extended card over Kafka. The server must be built with one.
- **Gap: discovery.** A client cannot yet fetch the card from `P.agent-cards` by itself. Today the client needs the card supplied in code, as the tests do. A Kafka-side card resolver is on the roadmap.

---

## Testing: what is covered and what is not

### What is covered (9 tests)

| Gate | What it checks | Tests |
|---|---|---|
| **Gate 1: spec conformance** | `kafka://` parsing and rejection, lowerCamelCase JSON, v1.0 enum strings, UTC timestamps, §5.4 error codes, `ServiceLoader` discovery | 6 unit tests in `Gate1SpecComplianceTest` |
| **Gate 2: SDK client plugin** | Official `Client` with `KafkaTransport` runs all seven core operations end to end. Also checks the audit topic and the AgentCard topic receive records. | `gate2AllSevenCoreOperationsAndAuditTopicOverKafka` |
| **Gate 3: binding selection** | With both `KafkaTransport` and `JSONRPCTransport` registered, the client selects Kafka under server preference and under client preference. | `gate3MultiBindingNegotiationSelectsKafkaByPreference` |
| **Gate 4: equivalence** | Kafka path matches an in-process `DefaultRequestHandler` for unary send, streaming (`countdown:3`), and the missing-task error code. | `gate4BehaviouralEquivalenceAgainstInProcessHandler` |

**About Gate 3:** the JSON-RPC interface in that test points at `http://127.0.0.1:1`, which refuses connections. The client selected Kafka and never tried JSON-RPC. The test proves selection works. It does not prove that one server serves both bindings, and it does not test fallback.

### What is not covered

- **Load and throughput.** No measurements. Nothing has been timed.
- **Concurrency.** Parallel clients, many streams at once, and backpressure have not been exercised.
- **Large payloads.** Kafka's default message limit is about 1 MB. Large `FilePart` or artifact payloads have not been tested, and there is no claim-check pattern.
- **Failure modes.** No broker restarts, network partitions, consumer rebalances, malformed or poison-pill records, or requests sent while the server is down.
- **Multiple partitions and replicas.** Topics are single-partition, and only one server instance is used.
- **Dual-binding server.** No test serves JSON-RPC and Kafka from one handler, or checks that a task created over one binding is visible over the other.
- **Fallback.** No test shows a client falling back to JSON-RPC when Kafka is unreachable.
- **Cross-SDK interop.** Nothing has been tested with `a2a-python` or `a2a-js`.
- **Security.** Plaintext only. No SASL, TLS, or ACLs.
- **The real HTTP JSON-RPC server.** Gate 4 compares against an in-process handler, not against a running Quarkus JSON-RPC server.

---

## Comparison with the original POC

| Aspect | Original POC (`a2a-kafka`) | v2 (this project) |
|---|---|---|
| A2A version | Pre-1.0 wire names (`message/send`, `tasks/cancel`). No version recorded in the code. | A2A v1.0.1 (`SendMessage`, `CancelTask`, and so on) |
| SDK | None. Hand-rolled `A2AEnvelope` and Jackson. | `a2a-java` 1.6.0.Final: `ClientTransport` SPI on the client, `RequestHandler` on the server |
| Client integration | Custom client class | Official `Client`, selected through `withTransport` |
| Binding identity | Placeholder `kafka://a2a` | Registered-style binding URI, plus `kafka://` endpoint |
| Multi-binding | Not supported | Client-side selection among interfaces, tested |
| Topics | Shared `a2a.requests` and `a2a.updates` | Per-client reply topics, shared requests and updates |
| Errors | Ad hoc | A2A error codes (§5.4) |
| Tests | Demo programs | 9 JUnit tests against a live broker |

---

## Performance, scalability and durability vs default A2A

These are **design-level estimates**, not measurements. Nothing in this project has been benchmarked against HTTP or gRPC.

### Performance

- **Single-call latency.** HTTP and gRPC should be faster for a single synchronous call. A Kafka call adds two broker round trips (request and reply), and `acks=all` adds replication wait. The added latency is likely in the low tens of milliseconds, but this is unmeasured.
- **Streaming.** Each streaming event is currently sent with a blocking `send().get()`. That keeps ordering simple but adds a broker round trip per event. Batching would reduce this, at the cost of latency.
- **Bursts.** Requests queue durably in `P.requests`, so a burst is absorbed rather than rejected. The server's worker pool is an unbounded cached pool, so it does not yet apply backpressure.
- **Payload size.** Kafka's default limit is about 1 MB per record. Larger artifacts need a claim-check pattern (store the blob externally, send a reference). This is not implemented.

### Scalability

- **Agent replicas.** Not supported. The server assigns partition 0 directly and keeps task state in memory. Running two instances would split task state.
- **Observers.** Strong. Any number of consumers can read `P.updates` without adding load to the agent.
- **Clients.** Per-client reply topics suit tens of long-lived clients. Thousands of short-lived clients would create too many topics. A shared, partitioned reply topic is the likely fix.
- **Topology.** Agents need only Kafka connectivity, not inbound HTTP. Adding a new consumer does not change callers.

### Durability

- **Requests.** Persisted in `P.requests` for 7 days. But the server starts from the end of the topic, so requests sent while it was down are not processed. Committed consumer offsets would fix this, and are not implemented.
- **Task state.** Lost on restart, because `InMemoryTaskStore` is not durable. A durable store is required for real recovery.
- **Events.** Kept in `P.updates` for 7 days, which gives an audit trail. Clients cannot yet resume from an offset (deviation X2).
- **Delivery.** At-least-once. There are no transactions and no idempotency checks.

### When to use which

- **Default HTTP or gRPC with SSE:** interactive and user-facing calls, external agents across organisations, very large numbers of ephemeral clients.
- **Kafka:** backend agent workflows, bursty or fan-out traffic, and systems that need a durable, replayable log of every task transition.

---

## Best of both: HTTP JSON-RPC and Kafka on one agent

### The idea

One `AgentCard` lists two interfaces, in preference order:

1. HTTP JSON-RPC, for browsers, partners, and other external callers.
2. The Kafka binding, for internal services and pipelines that want durable requests and replayable audit.

Both front ends feed the same agent logic.

```
            AgentCard.supportedInterfaces (ordered)
            1. JSONRPC  https://agent.example.com/rpc
            2. urn:example:a2a-binding:kafka:v2-experimental
                 kafka://broker:9092/a2a.weather-agent
                     │                          │
          HTTP JSON-RPC front end        KafkaAgentServer
          (external / UI / browsers)     (internal / pipelines)
                     └────────────┬─────────────┘
                                  ▼
                       one DefaultRequestHandler
                  (shared TaskStore + QueueManager)
                                  ▼
                            AgentExecutor
```

### The shared handler is essential

Both front ends must use the same `DefaultRequestHandler`, `TaskStore`, and `QueueManager`. If they do not, each front end holds its own copy of task state. A task created over Kafka would not be visible over HTTP, and the reverse.

`KafkaAgentServer` already takes a `RequestHandler` in its constructor, so it can share a handler with an HTTP front end. That has not been tested with a real HTTP server.

### Client selection

- **Server preference (default).** The client uses the first interface in the card that it has a transport for. The card's order decides.
- **Client preference (`useClientPreference(true)`).** The client's own order decides.

Gate 3 covers this selection behaviour, but only against an unreachable HTTP URL (see above).

### Uses

- **Graceful fallback.** Prefer Kafka, drop to HTTP when the broker is unreachable. **Not built or tested.**
- **Migration.** Move one caller at a time from HTTP to Kafka by changing that caller's preference. No agent changes.
- **Canary.** Send a slice of traffic through Kafka to test the durable path before making it the default.
- **Trust zones.** External callers authenticate over HTTP. Internal callers use Kafka with ACLs.

### Costs and risks

- **Two security models.** HTTP auth and Kafka ACLs are separate. A caller blocked on one side can still reach the agent through the other unless both are enforced.
- **Behaviour drift.** SSE and Kafka streaming differ in ordering, reconnection, and termination. Clients may see different event sequences depending on binding.
- **More tests.** Every operation needs checking on each binding, plus cross-binding cases.
- **More to run.** An HTTP server and a Kafka consumer, both in front of one shared store.
- **Multi-replica state.** Several agent instances need a shared, durable `TaskStore`. The in-memory store cannot provide this.

### Next step to make this real

1. Create a task over Kafka, then read it with `GetTask` over HTTP JSON-RPC, and check it matches.
2. Subscribe over HTTP while Kafka streams the same task, and compare the events.
3. Stop the Kafka side and check the client falls back to HTTP.

---

## Known limitations and deviations

These follow spec §11, plus gaps found while writing this README.

| # | Area | Limitation |
|---|---|---|
| X1 | Push notifications | Config operations not supported (`UnsupportedOperationError`). |
| X2 | Streaming resume | No offset resume. Clients must call `SubscribeToTask` again. |
| X3 | Service parameters | Only `a2a-protocol-version` and `a2a-tenant` are forwarded. |
| X4 | Payload encoding | Uses the SDK's JSON, not verified byte-for-byte against ProtoJSON. |
| X5 | Scaling | One server instance per prefix. In-memory task state. Partition 0 only. |
| X6 | Delivery | At-least-once. No transactions. |
| X7 | Security | Plaintext. No SASL, TLS, or ACL enforcement. |
| G1 | Request ordering | The spec (§6.5) says clients must send requests for one task in order. The server submits each request to an unbounded worker pool, so it does not enforce ordering. |
| G2 | Backpressure | The worker pool and streaming subscriptions are unbounded. |
| G3 | Offsets | The server starts at the end of `P.requests`, so requests sent while it was down are skipped. |
| G4 | Discovery | No Kafka-side AgentCard resolver. The card must be supplied in code. |
| G5 | Streaming cost | One blocking produce per streaming event. |
| G6 | Reply topic count | One topic per client. Does not scale to many short-lived clients. |

---

## Roadmap

**Near term (test and fix the prototype)**

- Dual-binding test: one handler serving HTTP JSON-RPC and Kafka, with cross-binding task visibility and streaming checks.
- Fallback test: Kafka down, client falls back to HTTP.
- Per-task ordering on the server (one serial lane per `taskId`).
- Bounded worker pool and backpressure.
- Multi-partition test, and a consumer-group version of `KafkaAgentServer` that commits offsets.
- Kafka-side AgentCard resolver that reads `P.agent-cards`.
- Load test with a published method and numbers.

**Later (production readiness)**

- Durable `TaskStore` and horizontal scaling with per-task partition ownership.
- Shared or bounded reply topics.
- SASL/SCRAM or mTLS, and topic ACLs.
- Claim-check pattern for large payloads.
- Cross-SDK interop tests with `a2a-python` and `a2a-js`.
- Proposal to the A2A project for a governed binding, if the design holds up.

---

## References

- A2A v1.0.1 specification: https://a2a-protocol.org/latest/specification/
- Custom protocol bindings: https://a2a-protocol.org/latest/topics/custom-protocol-bindings/
- `a2a-java` 1.6.0.Final: https://github.com/a2aproject/a2a-java/releases/tag/v1.6.0.Final
- Binding spec v0.2: `docs/a2a-kafka-binding-spec-v0.2.md`
- Design decisions: `docs/DECISIONS.md`
- Original POC: https://github.com/instaclustr/code-samples/tree/main/AI/A2A/a2a-kafka
