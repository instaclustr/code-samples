package org.example.a2akafka.client;

import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.example.a2akafka.protocol.KafkaBindingConstants;
import org.example.a2akafka.protocol.KafkaCodec;
import org.example.a2akafka.protocol.KafkaEndpoint;
import org.example.a2akafka.protocol.KafkaHeaders;
import org.example.a2akafka.protocol.KafkaTopicAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Official a2a-java 1.x {@link ClientTransport} implementation for the experimental
 * A2A-over-Kafka v2 binding (spec v0.2).
 */
public class KafkaTransport implements ClientTransport, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaTransport.class);

    private final AgentCard agentCard;
    private final AgentInterface agentInterface;
    private final KafkaEndpoint endpoint;
    private final KafkaTransportConfig config;
    private final String replyTopic;
    private final KafkaProducer<String, String> producer;
    private final KafkaConsumer<String, String> replyConsumer;
    private final Thread pollThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final Map<String, CompletableFuture<ReplyFrame>> pendingUnary = new ConcurrentHashMap<>();
    private final Map<String, StreamSubscription> activeStreams = new ConcurrentHashMap<>();

    public KafkaTransport(AgentCard agentCard, AgentInterface agentInterface, KafkaTransportConfig config)
            throws A2AClientException {
        this.agentCard = Objects.requireNonNull(agentCard, "agentCard must not be null");
        this.agentInterface = Objects.requireNonNull(agentInterface, "agentInterface must not be null");
        this.config = config != null ? config : KafkaTransportConfig.builder().build();
        try {
            this.endpoint = KafkaEndpoint.parse(agentInterface.url());
        } catch (IllegalArgumentException e) {
            throw new A2AClientException("Invalid Kafka AgentInterface URL: " + agentInterface.url(), e);
        }
        this.replyTopic = endpoint.repliesTopic(this.config.getClientId());

        try {
            if (this.config.isAutoCreateReplyTopic()) {
                KafkaTopicAdmin.ensureReplyTopic(
                        endpoint.bootstrapServers(), replyTopic, this.config.getKafkaProperties());
            }
            this.producer = createProducer(endpoint.bootstrapServers(), this.config);
            this.replyConsumer = createReplyConsumer(endpoint.bootstrapServers(), this.config);
        } catch (Exception e) {
            throw new A2AClientException("Failed to initialize KafkaTransport for " + endpoint.toUrl(), e);
        }

        CountDownLatch ready = new CountDownLatch(1);
        this.pollThread = new Thread(() -> runReplyLoop(ready), "a2a-kafka-reply-" + this.config.getClientId());
        this.pollThread.setDaemon(true);
        this.pollThread.start();
        try {
            if (!ready.await(15, TimeUnit.SECONDS)) {
                close();
                throw new A2AClientException("Timed out initializing Kafka reply consumer on " + replyTopic);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
            throw new A2AClientException("Interrupted while initializing Kafka reply consumer", e);
        }
    }

    public KafkaEndpoint getEndpoint() {
        return endpoint;
    }

    public String getReplyTopic() {
        return replyTopic;
    }

    @Override
    public EventKind sendMessage(MessageSendParams request, ClientCallContext context) throws A2AClientException {
        Objects.requireNonNull(request, "request must not be null");
        String key = (request.message() != null && request.message().taskId() != null)
                ? request.message().taskId()
                : null;
        ReplyFrame reply = invokeUnary(KafkaBindingConstants.METHOD_SEND_MESSAGE, key, request, request.tenant(), context);
        return KafkaCodec.decodeEventKind(reply.eventType(), reply.payload());
    }

    @Override
    public void sendMessageStreaming(
            MessageSendParams request,
            Consumer<StreamingEventKind> eventHandler,
            Consumer<Throwable> errorHandler,
            ClientCallContext context) throws A2AClientException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(eventHandler, "eventHandler must not be null");
        String key = (request.message() != null && request.message().taskId() != null)
                ? request.message().taskId()
                : null;
        invokeStreaming(
                KafkaBindingConstants.METHOD_SEND_STREAMING_MESSAGE,
                key,
                request,
                request.tenant(),
                eventHandler,
                errorHandler,
                context);
    }

    @Override
    public Task getTask(TaskQueryParams request, ClientCallContext context) throws A2AClientException {
        Objects.requireNonNull(request, "request must not be null");
        ReplyFrame reply = invokeUnary(KafkaBindingConstants.METHOD_GET_TASK, request.id(), request, request.tenant(), context);
        return KafkaCodec.fromJson(reply.payload(), Task.class);
    }

    @Override
    public Task cancelTask(CancelTaskParams request, ClientCallContext context) throws A2AClientException {
        Objects.requireNonNull(request, "request must not be null");
        ReplyFrame reply = invokeUnary(KafkaBindingConstants.METHOD_CANCEL_TASK, request.id(), request, request.tenant(), context);
        return KafkaCodec.fromJson(reply.payload(), Task.class);
    }

    @Override
    public ListTasksResult listTasks(ListTasksParams request, ClientCallContext context) throws A2AClientException {
        ListTasksParams params = request != null ? request : new ListTasksParams();
        ReplyFrame reply = invokeUnary(KafkaBindingConstants.METHOD_LIST_TASKS, null, params, params.tenant(), context);
        return KafkaCodec.fromJson(reply.payload(), ListTasksResult.class);
    }

    @Override
    public void subscribeToTask(
            TaskIdParams request,
            Consumer<StreamingEventKind> eventHandler,
            Consumer<Throwable> errorHandler,
            ClientCallContext context) throws A2AClientException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(eventHandler, "eventHandler must not be null");
        invokeStreaming(
                KafkaBindingConstants.METHOD_SUBSCRIBE_TO_TASK,
                request.id(),
                request,
                request.tenant(),
                eventHandler,
                errorHandler,
                context);
    }

    @Override
    public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams request, ClientCallContext context)
            throws A2AClientException {
        String tenant = request != null ? request.tenant() : null;
        ReplyFrame reply = invokeUnary(
                KafkaBindingConstants.METHOD_GET_EXTENDED_AGENT_CARD, null, request, tenant, context);
        return KafkaCodec.fromJson(reply.payload(), AgentCard.class);
    }

    // --- Push-notification config operations: out of scope in v2 (spec §11 deviation X1) ---

    @Override
    public TaskPushNotificationConfig createTaskPushNotificationConfiguration(
            TaskPushNotificationConfig request, ClientCallContext context) throws A2AClientException {
        throw unsupportedPushOp("CreateTaskPushNotificationConfig");
    }

    @Override
    public TaskPushNotificationConfig getTaskPushNotificationConfiguration(
            GetTaskPushNotificationConfigParams request, ClientCallContext context) throws A2AClientException {
        throw unsupportedPushOp("GetTaskPushNotificationConfig");
    }

    @Override
    public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(
            ListTaskPushNotificationConfigsParams request, ClientCallContext context) throws A2AClientException {
        throw unsupportedPushOp("ListTaskPushNotificationConfigs");
    }

    @Override
    public void deleteTaskPushNotificationConfigurations(
            DeleteTaskPushNotificationConfigParams request, ClientCallContext context) throws A2AClientException {
        throw unsupportedPushOp("DeleteTaskPushNotificationConfig");
    }

    private A2AClientException unsupportedPushOp(String op) {
        return new A2AClientException(
                op + " is not supported by the experimental Kafka binding v2 (spec deviation X1)",
                new UnsupportedOperationError());
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        replyConsumer.wakeup();
        try {
            pollThread.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            producer.close(Duration.ofSeconds(5));
        } catch (Exception e) {
            LOG.debug("Error closing Kafka producer", e);
        }
        A2AClientException closedEx = new A2AClientException("KafkaTransport closed");
        pendingUnary.forEach((id, future) -> future.completeExceptionally(closedEx));
        pendingUnary.clear();
        activeStreams.clear();
    }

    // --- Internal invocation & reply handling ---

    private ReplyFrame invokeUnary(
            String method, String taskKey, Object params, String paramTenant, ClientCallContext context)
            throws A2AClientException {
        ensureOpen();
        String correlationId = UUID.randomUUID().toString();
        CompletableFuture<ReplyFrame> future = new CompletableFuture<>();
        pendingUnary.put(correlationId, future);
        try {
            sendRequest(method, taskKey, correlationId, params, paramTenant, context);
            return future.get(config.getRequestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new A2AClientException(
                    "Timed out waiting for Kafka reply to " + method + " (correlationId=" + correlationId + ")", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof A2AClientException clientEx) {
                throw clientEx;
            }
            if (cause instanceof A2AError a2aErr) {
                throw new A2AClientException(a2aErr.getMessage(), a2aErr);
            }
            throw new A2AClientException("Kafka request " + method + " failed", cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new A2AClientException("Interrupted waiting for Kafka reply to " + method, e);
        } finally {
            pendingUnary.remove(correlationId);
        }
    }

    private void invokeStreaming(
            String method,
            String taskKey,
            Object params,
            String paramTenant,
            Consumer<StreamingEventKind> eventHandler,
            Consumer<Throwable> errorHandler,
            ClientCallContext context) throws A2AClientException {
        ensureOpen();
        String correlationId = UUID.randomUUID().toString();
        StreamSubscription subscription = new StreamSubscription(eventHandler, errorHandler);
        activeStreams.put(correlationId, subscription);
        try {
            sendRequest(method, taskKey, correlationId, params, paramTenant, context);
        } catch (A2AClientException e) {
            activeStreams.remove(correlationId);
            throw e;
        }
    }

    private void sendRequest(
            String method,
            String taskKey,
            String correlationId,
            Object params,
            String paramTenant,
            ClientCallContext context) throws A2AClientException {
        PayloadAndHeaders intercepted = applyInterceptors(method, params, context);
        String json = KafkaCodec.toJson(intercepted.getPayload());
        String recordKey = (taskKey != null && !taskKey.isBlank()) ? taskKey : correlationId;

        ProducerRecord<String, String> record = new ProducerRecord<>(endpoint.requestsTopic(), recordKey, json);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_CORRELATION_ID, correlationId);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_KIND, KafkaBindingConstants.KIND_REQUEST);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_METHOD, method);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_REPLY_TOPIC, replyTopic);
        KafkaHeaders.put(
                record.headers(),
                KafkaBindingConstants.HEADER_PROTOCOL_VERSION,
                agentInterface.protocolVersion() != null
                        ? agentInterface.protocolVersion()
                        : KafkaBindingConstants.PROTOCOL_VERSION);

        String tenant = resolveTenant(paramTenant, intercepted.getHeaders());
        if (tenant != null && !tenant.isBlank()) {
            KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_TENANT, tenant);
        }

        try {
            producer.send(record).get(config.getRequestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new A2AClientException("Failed to produce Kafka request for " + method, e);
        }
    }

    private PayloadAndHeaders applyInterceptors(String method, Object params, ClientCallContext context) {
        Map<String, String> headers = new HashMap<>();
        if (context != null && context.getHeaders() != null) {
            headers.putAll(context.getHeaders());
        }
        PayloadAndHeaders current = new PayloadAndHeaders(params, headers);
        List<ClientCallInterceptor> interceptors = config.getInterceptors();
        if (interceptors != null) {
            for (ClientCallInterceptor interceptor : interceptors) {
                current = interceptor.intercept(
                        method,
                        current.getPayload(),
                        current.getHeaders(),
                        agentCard,
                        context,
                        KafkaBindingConstants.PROTOCOL_BINDING);
            }
        }
        return current;
    }

    private String resolveTenant(String paramTenant, Map<String, String> headers) {
        if (headers != null && headers.containsKey(KafkaBindingConstants.HEADER_TENANT)) {
            return headers.get(KafkaBindingConstants.HEADER_TENANT);
        }
        if (paramTenant != null && !paramTenant.isBlank()) {
            return paramTenant;
        }
        return agentInterface.tenant();
    }

    private void runReplyLoop(CountDownLatch ready) {
        TopicPartition tp = new TopicPartition(replyTopic, 0);
        try {
            replyConsumer.assign(Collections.singletonList(tp));
            replyConsumer.seekToEnd(Collections.singletonList(tp));
            replyConsumer.position(tp); // force offset resolution before signalling ready
            ready.countDown();

            long idleTimeoutMs = config.getStreamingIdleTimeout().toMillis();
            while (!closed.get()) {
                ConsumerRecords<String, String> records = replyConsumer.poll(Duration.ofMillis(50));
                for (ConsumerRecord<String, String> record : records) {
                    handleReplyRecord(record);
                }
                checkStreamIdleTimeouts(idleTimeoutMs);
            }
        } catch (WakeupException e) {
            if (!closed.get()) {
                LOG.warn("Unexpected wakeup on Kafka reply consumer", e);
            }
        } catch (Exception e) {
            LOG.error("Fatal error in Kafka reply consumer loop", e);
            A2AClientException failure = new A2AClientException("Kafka reply consumer loop failed", e);
            pendingUnary.forEach((id, f) -> f.completeExceptionally(failure));
            activeStreams.values().forEach(s -> s.onError(failure));
        } finally {
            ready.countDown();
            try {
                replyConsumer.close(Duration.ofSeconds(3));
            } catch (Exception e) {
                LOG.debug("Error closing Kafka reply consumer", e);
            }
        }
    }

    private void handleReplyRecord(ConsumerRecord<String, String> record) {
        String correlationId = KafkaHeaders.get(record.headers(), KafkaBindingConstants.HEADER_CORRELATION_ID);
        String kind = KafkaHeaders.get(record.headers(), KafkaBindingConstants.HEADER_KIND);
        String eventType = KafkaHeaders.get(record.headers(), KafkaBindingConstants.HEADER_EVENT_TYPE);
        if (correlationId == null || kind == null) {
            LOG.warn("Skipping reply record without correlationId or kind at offset {}", record.offset());
            return;
        }

        CompletableFuture<ReplyFrame> unary = pendingUnary.get(correlationId);
        if (unary != null) {
            switch (kind) {
                case KafkaBindingConstants.KIND_RESPONSE ->
                        unary.complete(new ReplyFrame(kind, eventType, record.value()));
                case KafkaBindingConstants.KIND_ERROR -> {
                    A2AError error = KafkaCodec.decodeError(record.value());
                    unary.completeExceptionally(new A2AClientException(error.getMessage(), error));
                }
                case KafkaBindingConstants.KIND_END -> {
                    // unary response already delivered or will not arrive
                }
                default -> LOG.debug("Ignoring unexpected kind '{}' for unary correlationId={}", kind, correlationId);
            }
            return;
        }

        StreamSubscription stream = activeStreams.get(correlationId);
        if (stream != null) {
            stream.touch();
            switch (kind) {
                case KafkaBindingConstants.KIND_EVENT -> {
                    try {
                        StreamingEventKind event = KafkaCodec.decodeStreamingEvent(eventType, record.value());
                        stream.onEvent(event);
                    } catch (Exception e) {
                        activeStreams.remove(correlationId);
                        stream.onError(new A2AClientException("Failed to decode streaming event", e));
                    }
                }
                case KafkaBindingConstants.KIND_ERROR -> {
                    A2AError error = KafkaCodec.decodeError(record.value());
                    stream.onError(new A2AClientException(error.getMessage(), error));
                }
                case KafkaBindingConstants.KIND_END -> activeStreams.remove(correlationId);
                default -> LOG.debug("Ignoring unexpected kind '{}' for stream correlationId={}", kind, correlationId);
            }
        }
    }

    private void checkStreamIdleTimeouts(long idleTimeoutMs) {
        if (activeStreams.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, StreamSubscription> entry : activeStreams.entrySet()) {
            if (now - entry.getValue().lastActivityMs > idleTimeoutMs) {
                StreamSubscription removed = activeStreams.remove(entry.getKey());
                if (removed != null) {
                    removed.onError(new A2AClientException(
                            "Streaming idle timeout after " + idleTimeoutMs + " ms (correlationId=" + entry.getKey() + ")"));
                }
            }
        }
    }

    private void ensureOpen() throws A2AClientException {
        if (closed.get()) {
            throw new A2AClientException("KafkaTransport is closed");
        }
    }

    private static KafkaProducer<String, String> createProducer(String bootstrapServers, KafkaTransportConfig config) {
        Properties props = new Properties();
        props.putAll(config.getKafkaProperties());
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.putIfAbsent(ProducerConfig.ACKS_CONFIG, "all");
        props.putIfAbsent(ProducerConfig.CLIENT_ID_CONFIG, "a2a-client-producer-" + config.getClientId());
        return new KafkaProducer<>(props);
    }

    private static KafkaConsumer<String, String> createReplyConsumer(
            String bootstrapServers, KafkaTransportConfig config) {
        Properties props = new Properties();
        props.putAll(config.getKafkaProperties());
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.putIfAbsent(ConsumerConfig.CLIENT_ID_CONFIG, "a2a-client-consumer-" + config.getClientId());
        return new KafkaConsumer<>(props);
    }

    private record ReplyFrame(String kind, String eventType, String payload) {
    }

    private static final class StreamSubscription {
        private final Consumer<StreamingEventKind> eventHandler;
        private final Consumer<Throwable> errorHandler;
        private volatile long lastActivityMs = System.currentTimeMillis();

        StreamSubscription(Consumer<StreamingEventKind> eventHandler, Consumer<Throwable> errorHandler) {
            this.eventHandler = eventHandler;
            this.errorHandler = errorHandler;
        }

        void touch() {
            this.lastActivityMs = System.currentTimeMillis();
        }

        void onEvent(StreamingEventKind event) {
            eventHandler.accept(event);
        }

        void onError(Throwable error) {
            if (errorHandler != null) {
                errorHandler.accept(error);
            }
        }
    }
}
