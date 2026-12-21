package org.example.a2akafka.protocol;

/**
 * Wire-level constants for the experimental A2A-over-Kafka v2 binding
 * (see docs/a2a-kafka-binding-spec-v0.2.md).
 */
public final class KafkaBindingConstants {

    private KafkaBindingConstants() {
    }

    /** Custom binding URI per A2A §5.8 (spec §3.1). */
    public static final String PROTOCOL_BINDING = "urn:example:a2a-binding:kafka:v2-experimental";

    /** A2A protocol version advertised in AgentInterface and record headers. */
    public static final String PROTOCOL_VERSION = "1.0";

    // --- Record headers (spec §5.1) ---
    public static final String HEADER_CORRELATION_ID = "a2a-kafka-correlation-id";
    public static final String HEADER_KIND = "a2a-kafka-kind";
    public static final String HEADER_METHOD = "a2a-kafka-method";
    public static final String HEADER_REPLY_TOPIC = "a2a-kafka-reply-topic";
    public static final String HEADER_EVENT_TYPE = "a2a-kafka-event-type";
    public static final String HEADER_PROTOCOL_VERSION = "a2a-kafka-protocol-version";
    public static final String HEADER_TENANT = "a2a-tenant";

    // --- Record kinds (spec §5.1) ---
    public static final String KIND_REQUEST = "request";
    public static final String KIND_RESPONSE = "response";
    public static final String KIND_EVENT = "event";
    public static final String KIND_ERROR = "error";
    public static final String KIND_END = "end";

    // --- A2A v1.0 operation names (spec §6.1) ---
    public static final String METHOD_SEND_MESSAGE = "SendMessage";
    public static final String METHOD_SEND_STREAMING_MESSAGE = "SendStreamingMessage";
    public static final String METHOD_GET_TASK = "GetTask";
    public static final String METHOD_LIST_TASKS = "ListTasks";
    public static final String METHOD_CANCEL_TASK = "CancelTask";
    public static final String METHOD_SUBSCRIBE_TO_TASK = "SubscribeToTask";
    public static final String METHOD_GET_EXTENDED_AGENT_CARD = "GetExtendedAgentCard";

    // --- Event types (spec §5.1) ---
    public static final String EVENT_TYPE_TASK = "Task";
    public static final String EVENT_TYPE_MESSAGE = "Message";
    public static final String EVENT_TYPE_STATUS_UPDATE = "TaskStatusUpdateEvent";
    public static final String EVENT_TYPE_ARTIFACT_UPDATE = "TaskArtifactUpdateEvent";

    // --- Retention defaults (spec §4) ---
    public static final long REQUESTS_RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    public static final long UPDATES_RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    public static final long REPLIES_RETENTION_MS = 60L * 60 * 1000;

    // --- Topic naming helpers (spec §4) ---
    public static String requestsTopic(String prefix) {
        return prefix + ".requests";
    }

    public static String repliesTopic(String prefix, String clientId) {
        return prefix + ".replies." + clientId;
    }

    public static String updatesTopic(String prefix) {
        return prefix + ".updates";
    }

    public static String agentCardsTopic(String prefix) {
        return prefix + ".agent-cards";
    }
}
