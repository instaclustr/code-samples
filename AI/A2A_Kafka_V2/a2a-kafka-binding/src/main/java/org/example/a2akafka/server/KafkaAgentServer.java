package org.example.a2akafka.server;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.ExtendedAgentCardNotConfiguredError;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidRequestError;
import org.a2aproject.sdk.spec.JSONParseError;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.MethodNotFoundError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskQueryParams;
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
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Kafka server ingress adapter for the experimental A2A-over-Kafka v2 binding.
 * Consumes requests from {@code <prefix>.requests}, dispatches into an official a2a-java
 * {@link RequestHandler}, writes replies to {@code a2a-kafka-reply-topic}, and appends
 * task events to {@code <prefix>.updates} for audit/replay.
 */
public class KafkaAgentServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaAgentServer.class);

    private final AgentCard agentCard;
    private final AgentCard extendedAgentCard;
    private final RequestHandler requestHandler;
    private final KafkaEndpoint endpoint;
    private final Map<String, Object> extraKafkaProps;

    private final KafkaProducer<String, String> producer;
    private final KafkaConsumer<String, String> consumer;
    private final ExecutorService workers;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread pollThread;

    public KafkaAgentServer(
            AgentCard agentCard,
            AgentCard extendedAgentCard,
            RequestHandler requestHandler,
            KafkaEndpoint endpoint,
            Map<String, Object> extraKafkaProps) {
        this.agentCard = Objects.requireNonNull(agentCard, "agentCard must not be null");
        this.extendedAgentCard = extendedAgentCard;
        this.requestHandler = Objects.requireNonNull(requestHandler, "requestHandler must not be null");
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint must not be null");
        this.extraKafkaProps = extraKafkaProps != null ? Map.copyOf(extraKafkaProps) : Collections.emptyMap();

        KafkaTopicAdmin.ensureAgentTopics(endpoint.bootstrapServers(), endpoint, this.extraKafkaProps);
        this.producer = createProducer(endpoint.bootstrapServers(), endpoint.topicPrefix(), this.extraKafkaProps);
        this.consumer = createConsumer(endpoint.bootstrapServers(), endpoint.topicPrefix(), this.extraKafkaProps);
        this.workers = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "a2a-kafka-worker-" + endpoint.topicPrefix());
            t.setDaemon(true);
            return t;
        });
    }

    public KafkaAgentServer(AgentCard agentCard, RequestHandler requestHandler, KafkaEndpoint endpoint) {
        this(agentCard, null, requestHandler, endpoint, Collections.emptyMap());
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        publishAgentCard();

        CountDownLatch ready = new CountDownLatch(1);
        pollThread = new Thread(() -> runRequestLoop(ready), "a2a-kafka-server-" + endpoint.topicPrefix());
        pollThread.setDaemon(true);
        pollThread.start();
        try {
            if (!ready.await(15, TimeUnit.SECONDS)) {
                close();
                throw new IllegalStateException("Timed out starting KafkaAgentServer on " + endpoint.requestsTopic());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
            throw new IllegalStateException("Interrupted starting KafkaAgentServer", e);
        }
    }

    private void publishAgentCard() {
        String key = agentCard.name() != null ? agentCard.name() : endpoint.topicPrefix();
        ProducerRecord<String, String> record = new ProducerRecord<>(
                endpoint.agentCardsTopic(), key, KafkaCodec.toJson(agentCard));
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_PROTOCOL_VERSION, KafkaBindingConstants.PROTOCOL_VERSION);
        try {
            producer.send(record).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to publish AgentCard to " + endpoint.agentCardsTopic(), e);
        }
    }

    private void runRequestLoop(CountDownLatch ready) {
        TopicPartition tp = new TopicPartition(endpoint.requestsTopic(), 0);
        try {
            consumer.assign(Collections.singletonList(tp));
            consumer.seekToEnd(Collections.singletonList(tp));
            consumer.position(tp);
            ready.countDown();

            while (running.get()) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(50));
                for (ConsumerRecord<String, String> record : records) {
                    workers.submit(() -> handleRequest(record));
                }
            }
        } catch (WakeupException e) {
            if (running.get()) {
                LOG.warn("Unexpected wakeup on KafkaAgentServer consumer", e);
            }
        } catch (Exception e) {
            LOG.error("Fatal error in KafkaAgentServer request loop", e);
        } finally {
            ready.countDown();
            try {
                consumer.close(Duration.ofSeconds(3));
            } catch (Exception e) {
                LOG.debug("Error closing KafkaAgentServer consumer", e);
            }
        }
    }

    private void handleRequest(ConsumerRecord<String, String> record) {
        String correlationId = KafkaHeaders.get(record.headers(), KafkaBindingConstants.HEADER_CORRELATION_ID);
        String method = KafkaHeaders.get(record.headers(), KafkaBindingConstants.HEADER_METHOD);
        String replyTopic = KafkaHeaders.get(record.headers(), KafkaBindingConstants.HEADER_REPLY_TOPIC);
        String tenant = KafkaHeaders.get(record.headers(), KafkaBindingConstants.HEADER_TENANT);

        if (replyTopic == null || replyTopic.isBlank()) {
            LOG.warn("Skipping malformed request without reply topic at offset {}", record.offset());
            return;
        }
        if (correlationId == null || correlationId.isBlank() || method == null || method.isBlank()) {
            sendError(replyTopic, correlationId != null ? correlationId : "unknown",
                    new InvalidRequestError("Missing required headers: a2a-kafka-correlation-id or a2a-kafka-method"), false);
            return;
        }

        Map<String, Object> state = new HashMap<>();
        state.put(ServerCallContext.TRANSPORT_KEY, KafkaBindingConstants.PROTOCOL_BINDING);
        if (tenant != null && !tenant.isBlank()) {
            state.put("tenant", tenant);
        }
        ServerCallContext callContext = new ServerCallContext(
                UnauthenticatedUser.INSTANCE, state, Set.of(), KafkaBindingConstants.PROTOCOL_BINDING);

        try {
            switch (method) {
                case KafkaBindingConstants.METHOD_SEND_MESSAGE -> {
                    MessageSendParams params = parseParams(record.value(), MessageSendParams.class);
                    EventKind result = requestHandler.onMessageSend(params, callContext);
                    String eventType = KafkaCodec.eventTypeOf(result);
                    sendResponse(replyTopic, correlationId, eventType, KafkaCodec.toJson(result));
                    sendEnd(replyTopic, correlationId);
                    if (result instanceof Task task) {
                        publishAudit(task);
                    }
                }
                case KafkaBindingConstants.METHOD_SEND_STREAMING_MESSAGE -> {
                    MessageSendParams params = parseParams(record.value(), MessageSendParams.class);
                    Flow.Publisher<StreamingEventKind> publisher =
                            requestHandler.onMessageSendStream(params, callContext);
                    streamPublisherToReply(publisher, replyTopic, correlationId);
                }
                case KafkaBindingConstants.METHOD_GET_TASK -> {
                    TaskQueryParams params = parseParams(record.value(), TaskQueryParams.class);
                    Task task = requestHandler.onGetTask(params, callContext);
                    sendResponse(replyTopic, correlationId, KafkaBindingConstants.EVENT_TYPE_TASK, KafkaCodec.toJson(task));
                }
                case KafkaBindingConstants.METHOD_LIST_TASKS -> {
                    ListTasksParams params = (record.value() == null || record.value().isBlank())
                            ? new ListTasksParams()
                            : parseParams(record.value(), ListTasksParams.class);
                    ListTasksResult result = requestHandler.onListTasks(params, callContext);
                    sendResponse(replyTopic, correlationId, null, KafkaCodec.toJson(result));
                }
                case KafkaBindingConstants.METHOD_CANCEL_TASK -> {
                    CancelTaskParams params = parseParams(record.value(), CancelTaskParams.class);
                    Task task = requestHandler.onCancelTask(params, callContext);
                    sendResponse(replyTopic, correlationId, KafkaBindingConstants.EVENT_TYPE_TASK, KafkaCodec.toJson(task));
                    publishAudit(task);
                }
                case KafkaBindingConstants.METHOD_SUBSCRIBE_TO_TASK -> {
                    TaskIdParams params = parseParams(record.value(), TaskIdParams.class);
                    Flow.Publisher<StreamingEventKind> publisher =
                            requestHandler.onSubscribeToTask(params, callContext);
                    streamPublisherToReply(publisher, replyTopic, correlationId);
                }
                case KafkaBindingConstants.METHOD_GET_EXTENDED_AGENT_CARD -> {
                    if (record.value() != null && !record.value().isBlank()) {
                        parseParams(record.value(), GetExtendedAgentCardParams.class);
                    }
                    if (extendedAgentCard == null) {
                        throw new ExtendedAgentCardNotConfiguredError(null, "Extended agent card is not configured", null);
                    }
                    sendResponse(replyTopic, correlationId, null, KafkaCodec.toJson(extendedAgentCard));
                }
                default -> throw new MethodNotFoundError(null, "Unknown A2A method: " + method, null);
            }
        } catch (A2AError a2aError) {
            boolean isStream = KafkaBindingConstants.METHOD_SEND_STREAMING_MESSAGE.equals(method)
                    || KafkaBindingConstants.METHOD_SUBSCRIBE_TO_TASK.equals(method);
            sendError(replyTopic, correlationId, a2aError, isStream);
        } catch (Exception e) {
            LOG.error("Unhandled exception processing A2A Kafka method {}", method, e);
            boolean isStream = KafkaBindingConstants.METHOD_SEND_STREAMING_MESSAGE.equals(method)
                    || KafkaBindingConstants.METHOD_SUBSCRIBE_TO_TASK.equals(method);
            sendError(replyTopic, correlationId, new InternalError(e.getMessage()), isStream);
        }
    }

    private <T> T parseParams(String json, Class<T> type) throws A2AError {
        if (json == null || json.isBlank()) {
            throw new InvalidRequestError("Empty JSON request body for " + type.getSimpleName());
        }
        try {
            T parsed = KafkaCodec.fromJson(json, type);
            if (parsed == null) {
                throw new InvalidRequestError("Null JSON request body for " + type.getSimpleName());
            }
            return parsed;
        } catch (IllegalArgumentException e) {
            throw new JSONParseError("Failed to parse JSON for " + type.getSimpleName() + ": " + e.getMessage());
        }
    }

    private void streamPublisherToReply(
            Flow.Publisher<StreamingEventKind> publisher, String replyTopic, String correlationId) {
        publisher.subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription subscription;

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                this.subscription = subscription;
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamingEventKind item) {
                try {
                    String eventType = KafkaCodec.eventTypeOf(item);
                    String json = KafkaCodec.toJson(item);
                    sendEvent(replyTopic, correlationId, eventType, json);
                    publishAudit(item);
                } catch (Exception e) {
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    sendError(replyTopic, correlationId, new InternalError(e.getMessage()), true);
                }
            }

            @Override
            public void onError(Throwable throwable) {
                A2AError error = (throwable instanceof A2AError a2a)
                        ? a2a
                        : new InternalError(throwable.getMessage());
                sendError(replyTopic, correlationId, error, true);
            }

            @Override
            public void onComplete() {
                sendEnd(replyTopic, correlationId);
            }
        });
    }

    private void sendResponse(String replyTopic, String correlationId, String eventType, String json) {
        ProducerRecord<String, String> record = new ProducerRecord<>(replyTopic, correlationId, json);
        addCommonReplyHeaders(record, correlationId, KafkaBindingConstants.KIND_RESPONSE);
        if (eventType != null) {
            KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_EVENT_TYPE, eventType);
        }
        sendSync(record);
    }

    private void sendEvent(String replyTopic, String correlationId, String eventType, String json) {
        ProducerRecord<String, String> record = new ProducerRecord<>(replyTopic, correlationId, json);
        addCommonReplyHeaders(record, correlationId, KafkaBindingConstants.KIND_EVENT);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_EVENT_TYPE, eventType);
        sendSync(record);
    }

    private void sendError(String replyTopic, String correlationId, A2AError error, boolean emitEndAfter) {
        ProducerRecord<String, String> record = new ProducerRecord<>(replyTopic, correlationId, KafkaCodec.encodeError(error));
        addCommonReplyHeaders(record, correlationId, KafkaBindingConstants.KIND_ERROR);
        sendSync(record);
        if (emitEndAfter) {
            sendEnd(replyTopic, correlationId);
        }
    }

    private void sendEnd(String replyTopic, String correlationId) {
        ProducerRecord<String, String> record = new ProducerRecord<>(replyTopic, correlationId, "");
        addCommonReplyHeaders(record, correlationId, KafkaBindingConstants.KIND_END);
        sendSync(record);
    }

    private void publishAudit(Object event) {
        String taskId = KafkaCodec.taskIdOf(event);
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        ProducerRecord<String, String> record = new ProducerRecord<>(
                endpoint.updatesTopic(), taskId, KafkaCodec.toJson(event));
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_KIND, KafkaBindingConstants.KIND_EVENT);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_EVENT_TYPE, KafkaCodec.eventTypeOf(event));
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_PROTOCOL_VERSION, KafkaBindingConstants.PROTOCOL_VERSION);
        producer.send(record);
    }

    private void addCommonReplyHeaders(ProducerRecord<String, String> record, String correlationId, String kind) {
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_CORRELATION_ID, correlationId);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_KIND, kind);
        KafkaHeaders.put(record.headers(), KafkaBindingConstants.HEADER_PROTOCOL_VERSION, KafkaBindingConstants.PROTOCOL_VERSION);
    }

    private void sendSync(ProducerRecord<String, String> record) {
        try {
            producer.send(record).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            LOG.error("Failed to send reply record to {}", record.topic(), e);
        }
    }

    @Override
    public void close() {
        if (!running.compareAndSet(false, true) && !running.compareAndSet(true, false)) {
            // already stopped
        }
        running.set(false);
        consumer.wakeup();
        if (pollThread != null) {
            try {
                pollThread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        workers.shutdownNow();
        try {
            producer.close(Duration.ofSeconds(5));
        } catch (Exception e) {
            LOG.debug("Error closing KafkaAgentServer producer", e);
        }
    }

    private static KafkaProducer<String, String> createProducer(
            String bootstrapServers, String prefix, Map<String, Object> extraProps) {
        Properties props = new Properties();
        props.putAll(extraProps);
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.putIfAbsent(ProducerConfig.ACKS_CONFIG, "all");
        props.putIfAbsent(ProducerConfig.CLIENT_ID_CONFIG, "a2a-server-producer-" + prefix);
        return new KafkaProducer<>(props);
    }

    private static KafkaConsumer<String, String> createConsumer(
            String bootstrapServers, String prefix, Map<String, Object> extraProps) {
        Properties props = new Properties();
        props.putAll(extraProps);
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.putIfAbsent(ConsumerConfig.CLIENT_ID_CONFIG, "a2a-server-consumer-" + prefix);
        return new KafkaConsumer<>(props);
    }
}
