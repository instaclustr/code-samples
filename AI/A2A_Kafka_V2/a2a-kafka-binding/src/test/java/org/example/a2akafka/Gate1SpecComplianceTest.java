package org.example.a2akafka;

import org.a2aproject.sdk.client.transport.spi.ClientTransportProvider;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.ExtendedAgentCardNotConfiguredError;
import org.a2aproject.sdk.spec.JSONParseError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MethodNotFoundError;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.example.a2akafka.client.KafkaTransport;
import org.example.a2akafka.client.KafkaTransportProvider;
import org.example.a2akafka.protocol.KafkaBindingConstants;
import org.example.a2akafka.protocol.KafkaCodec;
import org.example.a2akafka.protocol.KafkaEndpoint;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Gate 1: Spec conformance unit tests (URL format, wire JSON, error codes, SPI discovery).
 */
class Gate1SpecComplianceTest {

    @Test
    void endpointParsesValidSingleAndMultiBootstrapUrls() {
        KafkaEndpoint single = KafkaEndpoint.parse("kafka://localhost:9092/a2a.weather-agent");
        assertEquals("localhost:9092", single.bootstrapServers());
        assertEquals("a2a.weather-agent", single.topicPrefix());
        assertEquals("a2a.weather-agent.requests", single.requestsTopic());
        assertEquals("a2a.weather-agent.updates", single.updatesTopic());
        assertEquals("a2a.weather-agent.agent-cards", single.agentCardsTopic());
        assertEquals("a2a.weather-agent.replies.c1", single.repliesTopic("c1"));

        KafkaEndpoint multi = KafkaEndpoint.parse("kafka://b1:9092,b2:9092/agent_01");
        assertEquals("b1:9092,b2:9092", multi.bootstrapServers());
        assertEquals("agent_01", multi.topicPrefix());
    }

    @Test
    void endpointRejectsInvalidUrls() {
        assertThrows(IllegalArgumentException.class, () -> KafkaEndpoint.parse("http://localhost:9092/a2a"));
        assertThrows(IllegalArgumentException.class, () -> KafkaEndpoint.parse("kafka://localhost:9092"));
        assertThrows(IllegalArgumentException.class, () -> KafkaEndpoint.parse("kafka://localhost:9092/a/b"));
        assertThrows(IllegalArgumentException.class, () -> KafkaEndpoint.parse("kafka://localhost:9092/a?x=1"));
        assertThrows(IllegalArgumentException.class, () -> KafkaEndpoint.parse("kafka://localhost/a2a"));
        assertThrows(IllegalArgumentException.class, () -> KafkaEndpoint.parse("kafka://localhost:9092/bad prefix"));
    }

    @Test
    void wireJsonUsesLowerCamelCaseAndV1EnumNamesAndIso8601Utc() {
        OffsetDateTime ts = OffsetDateTime.of(2026, 12, 21, 14, 0, 0, 0, ZoneOffset.UTC);
        Message msg = Message.builder()
                .messageId("m-1")
                .role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("hello world")))
                .build();
        Task task = Task.builder()
                .id("task-123")
                .contextId("ctx-456")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED, msg, ts))
                .build();

        String json = KafkaCodec.toJson(task);
        assertTrue(json.contains("\"contextId\":\"ctx-456\""), "Expected lowerCamelCase contextId in: " + json);
        assertTrue(json.contains("TASK_STATE_COMPLETED"), "Expected v1.0 TaskState enum in: " + json);
        assertTrue(json.contains("ROLE_AGENT"), "Expected v1.0 Message.Role enum in: " + json);
        assertTrue(json.contains("2026-12-21T14:00:00Z"), "Expected ISO 8601 UTC timestamp in: " + json);

        Task roundTripped = (Task) KafkaCodec.decodeEventKind(KafkaBindingConstants.EVENT_TYPE_TASK, json);
        assertEquals("task-123", roundTripped.id());
        assertEquals("ctx-456", roundTripped.contextId());
        assertEquals(TaskState.TASK_STATE_COMPLETED, roundTripped.status().state());
    }

    @Test
    void streamingStatusEventRoundTripsCleanly() {
        TaskStatusUpdateEvent evt = TaskStatusUpdateEvent.builder()
                .taskId("t-1")
                .contextId("c-1")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .build();
        String json = KafkaCodec.toJson(evt);
        assertEquals(KafkaBindingConstants.EVENT_TYPE_STATUS_UPDATE, KafkaCodec.eventTypeOf(evt));
        assertEquals("t-1", KafkaCodec.taskIdOf(evt));

        TaskStatusUpdateEvent decoded = (TaskStatusUpdateEvent) KafkaCodec.decodeStreamingEvent(
                KafkaBindingConstants.EVENT_TYPE_STATUS_UPDATE, json);
        assertEquals("t-1", decoded.taskId());
        assertEquals(TaskState.TASK_STATE_WORKING, decoded.status().state());
    }

    @Test
    void errorCodesMatchA2ASection54() {
        assertErrorCodeRoundTrips(new TaskNotFoundError(), -32001);
        assertErrorCodeRoundTrips(new TaskNotCancelableError(), -32002);
        assertErrorCodeRoundTrips(new UnsupportedOperationError(), -32004);
        assertErrorCodeRoundTrips(new ExtendedAgentCardNotConfiguredError(null, "not configured", null), -32007);
        assertErrorCodeRoundTrips(new MethodNotFoundError(), -32601);
        assertErrorCodeRoundTrips(new JSONParseError(), -32700);
    }

    private void assertErrorCodeRoundTrips(A2AError error, int expectedCode) {
        String json = KafkaCodec.encodeError(error);
        A2AError decoded = KafkaCodec.decodeError(json);
        assertEquals(expectedCode, decoded.getCode(), "JSON was: " + json);
    }

    @Test
    void serviceLoaderDiscoversKafkaTransportProvider() {
        ServiceLoader<ClientTransportProvider> loader = ServiceLoader.load(ClientTransportProvider.class);
        KafkaTransportProvider found = null;
        for (ClientTransportProvider<?, ?> provider : loader) {
            if (provider instanceof KafkaTransportProvider kp) {
                found = kp;
                break;
            }
        }
        assertNotNull(found, "KafkaTransportProvider must be registered in META-INF/services");
        assertEquals(KafkaBindingConstants.PROTOCOL_BINDING, found.getTransportProtocol());
        assertEquals(KafkaTransport.class, found.getTransportProtocolClass());
        assertTrue(found.supportsTenantRouting());
    }
}
