package org.example.a2akafka.protocol;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;

/**
 * JSON codec for A2A v1.0 payloads using the a2a-java SDK's {@link JsonUtil}.
 */
public final class KafkaCodec {

    private KafkaCodec() {
    }

    public static String toJson(Object value) {
        if (value == null) {
            return "";
        }
        try {
            return JsonUtil.toJson(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to serialize A2A object of type " + value.getClass().getName(), e);
        }
    }

    public static <T> T fromJson(String json, Class<T> type) {
        try {
            return JsonUtil.fromJson(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to deserialize A2A JSON as " + type.getSimpleName(), e);
        }
    }

    public static String eventTypeOf(Object event) {
        if (event instanceof Task) {
            return KafkaBindingConstants.EVENT_TYPE_TASK;
        }
        if (event instanceof Message) {
            return KafkaBindingConstants.EVENT_TYPE_MESSAGE;
        }
        if (event instanceof TaskStatusUpdateEvent) {
            return KafkaBindingConstants.EVENT_TYPE_STATUS_UPDATE;
        }
        if (event instanceof TaskArtifactUpdateEvent) {
            return KafkaBindingConstants.EVENT_TYPE_ARTIFACT_UPDATE;
        }
        throw new IllegalArgumentException("Unsupported A2A event type: " + (event == null ? "null" : event.getClass().getName()));
    }

    public static EventKind decodeEventKind(String eventType, String json) {
        if (eventType == null) {
            throw new IllegalArgumentException("Missing " + KafkaBindingConstants.HEADER_EVENT_TYPE + " header");
        }
        return switch (eventType) {
            case KafkaBindingConstants.EVENT_TYPE_TASK -> fromJson(json, Task.class);
            case KafkaBindingConstants.EVENT_TYPE_MESSAGE -> fromJson(json, Message.class);
            case KafkaBindingConstants.EVENT_TYPE_STATUS_UPDATE -> fromJson(json, TaskStatusUpdateEvent.class);
            case KafkaBindingConstants.EVENT_TYPE_ARTIFACT_UPDATE -> fromJson(json, TaskArtifactUpdateEvent.class);
            default -> throw new IllegalArgumentException("Unknown A2A event type: " + eventType);
        };
    }

    public static StreamingEventKind decodeStreamingEvent(String eventType, String json) {
        EventKind decoded = decodeEventKind(eventType, json);
        if (decoded instanceof StreamingEventKind streaming) {
            return streaming;
        }
        throw new IllegalArgumentException("Decoded event is not a StreamingEventKind: " + eventType);
    }

    public static String taskIdOf(Object event) {
        if (event instanceof Task task) {
            return task.id();
        }
        if (event instanceof TaskStatusUpdateEvent status) {
            return status.taskId();
        }
        if (event instanceof TaskArtifactUpdateEvent artifact) {
            return artifact.taskId();
        }
        if (event instanceof Message msg) {
            return msg.taskId();
        }
        return null;
    }

    public static String encodeError(A2AError error) {
        return toJson(error);
    }

    public static A2AError decodeError(String json) {
        return fromJson(json, A2AError.class);
    }
}
