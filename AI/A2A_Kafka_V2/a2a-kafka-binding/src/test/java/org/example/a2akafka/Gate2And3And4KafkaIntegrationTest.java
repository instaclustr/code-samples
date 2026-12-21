package org.example.a2akafka;

import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfigBuilder;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.example.a2akafka.client.KafkaTransport;
import org.example.a2akafka.client.KafkaTransportConfig;
import org.example.a2akafka.protocol.KafkaBindingConstants;
import org.example.a2akafka.protocol.KafkaEndpoint;
import org.example.a2akafka.server.KafkaAgentServer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests against a live Kafka broker (default localhost:9092):
 * <ul>
 *   <li>Gate 2: Official a2a-java 1.6.0 {@link Client} using {@link KafkaTransport} across all 7 core ops</li>
 *   <li>Gate 3: Multi-binding negotiation (Kafka + JSON-RPC in AgentCard.supportedInterfaces)</li>
 *   <li>Gate 4: Behavioural equivalence vs in-process {@code DefaultRequestHandler}</li>
 * </ul>
 */
class Gate2And3And4KafkaIntegrationTest {

    private static final String BOOTSTRAP = System.getProperty("kafka.bootstrap", "localhost:9092");

    private static AgentCard buildCard(String name, List<AgentInterface> interfaces, boolean extended) {
        return AgentCard.builder()
                .name(name)
                .description("Experimental A2A v1.0.1 Kafka agent")
                .version("0.2.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .extendedAgentCard(extended)
                        .build())
                .defaultInputModes(List.of("text/plain"))
                .defaultOutputModes(List.of("text/plain"))
                .skills(List.of())
                .supportedInterfaces(interfaces)
                .build();
    }

    private static Message userMessage(String text) {
        return Message.builder()
                .messageId(UUID.randomUUID().toString())
                .role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text)))
                .build();
    }

    @Test
    void gate2AllSevenCoreOperationsAndAuditTopicOverKafka() throws Exception {
        String prefix = "a2a.v2.g2." + UUID.randomUUID().toString().substring(0, 8);
        KafkaEndpoint endpoint = new KafkaEndpoint(BOOTSTRAP, prefix);
        AgentInterface kafkaIface = new AgentInterface(
                KafkaBindingConstants.PROTOCOL_BINDING, endpoint.toUrl(), null, KafkaBindingConstants.PROTOCOL_VERSION);
        AgentCard publicCard = buildCard("countdown-agent", List.of(kafkaIface), true);
        AgentCard extendedCard = buildCard("countdown-agent-extended", List.of(kafkaIface), true);

        try (TestCountdownAgentExecutor.HandlerBundle bundle =
                     TestCountdownAgentExecutor.createHandlerBundle(new TestCountdownAgentExecutor());
             KafkaAgentServer server = new KafkaAgentServer(
                     publicCard, extendedCard, bundle.handler(), endpoint, Map.of())) {

            server.start();

            // 1. SendMessage (non-streaming via official Client with streaming=false)
            try (Client unaryClient = Client.builder(publicCard)
                    .clientConfig(ClientConfig.builder().setStreaming(false).build())
                    .withTransport(KafkaTransport.class, KafkaTransportConfig.builder().build())
                    .build()) {

                CountDownLatch done = new CountDownLatch(1);
                AtomicReference<Task> taskRef = new AtomicReference<>();
                AtomicReference<Throwable> errRef = new AtomicReference<>();

                unaryClient.sendMessage(
                        userMessage("hello kafka"),
                        List.of((event, card) -> {
                            if (event instanceof TaskEvent te) {
                                taskRef.set(te.getTask());
                                done.countDown();
                            }
                        }),
                        t -> {
                            errRef.set(t);
                            done.countDown();
                        },
                        null);

                assertTrue(done.await(15, TimeUnit.SECONDS), "Timed out waiting for SendMessage reply");
                assertNull(errRef.get(), "Unexpected error: " + errRef.get());
                Task echoTask = taskRef.get();
                assertNotNull(echoTask);
                assertEquals(TaskState.TASK_STATE_COMPLETED, echoTask.status().state());
                assertEquals(1, echoTask.artifacts().size());
                assertEquals("Echo: hello kafka", ((TextPart) echoTask.artifacts().get(0).parts().get(0)).text());

                // 2. GetTask (existing)
                Task fetched = unaryClient.getTask(new TaskQueryParams(echoTask.id()), null);
                assertEquals(echoTask.id(), fetched.id());
                assertEquals(TaskState.TASK_STATE_COMPLETED, fetched.status().state());

                // 2b. GetTask (missing -> A2A -32001 TaskNotFoundError)
                A2AClientException notFoundEx = assertThrows(
                        A2AClientException.class,
                        () -> unaryClient.getTask(new TaskQueryParams("no-such-task"), null));
                assertInstanceOf(A2AError.class, notFoundEx.getCause());
                assertEquals(-32001, ((A2AError) notFoundEx.getCause()).getCode());

                // 3. ListTasks
                ListTasksResult listed = unaryClient.listTasks(new ListTasksParams(), null);
                assertTrue(listed.tasks().stream().anyMatch(t -> t.id().equals(echoTask.id())));

                // 4. GetExtendedAgentCard
                AgentCard ext = unaryClient.getExtendedAgentCard(null, null);
                assertEquals("countdown-agent-extended", ext.name());

                // 5. Push notification config op -> UnsupportedOperationError (deviation X1)
                A2AClientException pushEx = assertThrows(
                        A2AClientException.class,
                        () -> unaryClient.createTaskPushNotificationConfiguration(
                                TaskPushNotificationConfig.builder().id("p1").taskId(echoTask.id()).url("https://example.com").build(),
                                null));
                assertInstanceOf(UnsupportedOperationError.class, pushEx.getCause());
            }

            // 6. SendStreamingMessage (countdown:3)
            try (Client streamClient = Client.builder(publicCard)
                    .clientConfig(ClientConfig.builder().setStreaming(true).build())
                    .withTransport(KafkaTransport.class, KafkaTransportConfig.builder().build())
                    .build()) {

                CountDownLatch completed = new CountDownLatch(1);
                List<ClientEvent> events = new CopyOnWriteArrayList<>();
                AtomicReference<Throwable> streamErr = new AtomicReference<>();

                streamClient.sendMessage(
                        userMessage("countdown:3"),
                        List.of((event, card) -> {
                            events.add(event);
                            if (event instanceof TaskUpdateEvent tue
                                    && tue.getTask().status().state() == TaskState.TASK_STATE_COMPLETED) {
                                completed.countDown();
                            } else if (event instanceof TaskEvent te
                                    && te.getTask().status().state() == TaskState.TASK_STATE_COMPLETED) {
                                completed.countDown();
                            }
                        }),
                        t -> {
                            streamErr.set(t);
                            completed.countDown();
                        },
                        null);

                assertTrue(completed.await(15, TimeUnit.SECONDS), "Timed out waiting for streaming countdown");
                assertNull(streamErr.get(), "Unexpected streaming error: " + streamErr.get());

                List<String> artifactTexts = events.stream()
                        .filter(e -> e instanceof TaskUpdateEvent tue && tue.getUpdateEvent() instanceof TaskArtifactUpdateEvent)
                        .map(e -> (TaskArtifactUpdateEvent) ((TaskUpdateEvent) e).getUpdateEvent())
                        .map(a -> ((TextPart) a.artifact().parts().get(0)).text())
                        .toList();
                assertEquals(List.of("tick-3", "tick-2", "tick-1"), artifactTexts);

                // 7. SubscribeToTask + CancelTask on a slow countdown
                CountDownLatch gotTaskId = new CountDownLatch(1);
                AtomicReference<String> slowTaskId = new AtomicReference<>();
                CountDownLatch subDone = new CountDownLatch(1);
                List<ClientEvent> subEvents = new CopyOnWriteArrayList<>();

                streamClient.sendMessage(
                        userMessage("slow-countdown:10"),
                        List.of((event, card) -> {
                            if (event instanceof TaskEvent te) {
                                slowTaskId.compareAndSet(null, te.getTask().id());
                                gotTaskId.countDown();
                            } else if (event instanceof TaskUpdateEvent tue) {
                                slowTaskId.compareAndSet(null, tue.getTask().id());
                                gotTaskId.countDown();
                            }
                        }),
                        t -> {},
                        null);

                assertTrue(gotTaskId.await(10, TimeUnit.SECONDS), "Timed out getting slow taskId");
                String tid = slowTaskId.get();
                assertNotNull(tid);

                // Subscribe to the running task
                streamClient.subscribeToTask(
                        new TaskIdParams(tid),
                        List.of((event, card) -> {
                            subEvents.add(event);
                            if (event instanceof TaskUpdateEvent tue && tue.getTask().status().state().isFinal()) {
                                subDone.countDown();
                            } else if (event instanceof TaskEvent te && te.getTask().status().state().isFinal()) {
                                subDone.countDown();
                            }
                        }),
                        t -> subDone.countDown(),
                        null);

                // Cancel the running task
                Task canceled = streamClient.cancelTask(new CancelTaskParams(tid), null);
                assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status().state());
                assertTrue(subDone.await(10, TimeUnit.SECONDS), "Subscriber should observe terminal CANCELED state");
                assertFalse(subEvents.isEmpty(), "SubscribeToTask should have delivered at least one event");
            }

            // Verify audit topic (<prefix>.updates) and agent-cards topic (<prefix>.agent-cards)
            assertTrue(countRecords(endpoint.agentCardsTopic()) >= 1, "AgentCard must be published to agent-cards topic");
            assertTrue(countRecords(endpoint.updatesTopic()) >= 4, "Task events must be published to updates audit topic");
        }
    }

    @Test
    void gate3MultiBindingNegotiationSelectsKafkaByPreference() throws Exception {
        String prefix = "a2a.v2.g3." + UUID.randomUUID().toString().substring(0, 8);
        KafkaEndpoint endpoint = new KafkaEndpoint(BOOTSTRAP, prefix);
        AgentInterface kafkaIface = new AgentInterface(
                KafkaBindingConstants.PROTOCOL_BINDING, endpoint.toUrl(), null, KafkaBindingConstants.PROTOCOL_VERSION);
        AgentInterface jsonRpcIface = new AgentInterface(
                "JSONRPC", "http://127.0.0.1:1/unreachable-jsonrpc", null, KafkaBindingConstants.PROTOCOL_VERSION);

        // Server prefers Kafka first, JSON-RPC second
        AgentCard kafkaFirstCard = buildCard("multi-binding-agent", List.of(kafkaIface, jsonRpcIface), false);

        try (TestCountdownAgentExecutor.HandlerBundle bundle =
                     TestCountdownAgentExecutor.createHandlerBundle(new TestCountdownAgentExecutor());
             KafkaAgentServer server = new KafkaAgentServer(kafkaFirstCard, bundle.handler(), endpoint)) {

            server.start();

            // Register BOTH JSONRPCTransport and KafkaTransport on the official Client.
            // Server preference lists Kafka first, so Client must pick Kafka and succeed
            // even though the JSON-RPC URL is unreachable.
            try (Client client = Client.builder(kafkaFirstCard)
                    .clientConfig(ClientConfig.builder().setStreaming(false).build())
                    .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfigBuilder())
                    .withTransport(KafkaTransport.class, KafkaTransportConfig.builder().build())
                    .build()) {

                CountDownLatch done = new CountDownLatch(1);
                AtomicReference<Task> result = new AtomicReference<>();
                client.sendMessage(
                        userMessage("negotiated-kafka"),
                        List.of((ev, c) -> {
                            if (ev instanceof TaskEvent te) {
                                result.set(te.getTask());
                                done.countDown();
                            }
                        }),
                        t -> done.countDown(),
                        null);

                assertTrue(done.await(15, TimeUnit.SECONDS));
                assertNotNull(result.get(), "Client should have negotiated KafkaTransport");
                assertEquals(TaskState.TASK_STATE_COMPLETED, result.get().status().state());
            }

            // Now reverse the card order (JSON-RPC first, Kafka second) and enable client preference
            // with Kafka registered first on the client -> client preference picks Kafka!
            AgentCard jsonRpcFirstCard = buildCard("multi-binding-agent", List.of(jsonRpcIface, kafkaIface), false);
            try (Client client = Client.builder(jsonRpcFirstCard)
                    .clientConfig(ClientConfig.builder().setStreaming(false).setUseClientPreference(true).build())
                    .withTransport(KafkaTransport.class, KafkaTransportConfig.builder().build())
                    .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfigBuilder())
                    .build()) {

                CountDownLatch done = new CountDownLatch(1);
                AtomicReference<Task> result = new AtomicReference<>();
                client.sendMessage(
                        userMessage("client-pref-kafka"),
                        List.of((ev, c) -> {
                            if (ev instanceof TaskEvent te) {
                                result.set(te.getTask());
                                done.countDown();
                            }
                        }),
                        t -> done.countDown(),
                        null);

                assertTrue(done.await(15, TimeUnit.SECONDS));
                assertNotNull(result.get(), "Client preference should have picked KafkaTransport");
                assertEquals(TaskState.TASK_STATE_COMPLETED, result.get().status().state());
            }
        }
    }

    @Test
    void gate4BehaviouralEquivalenceAgainstInProcessHandler() throws Exception {
        String prefix = "a2a.v2.g4." + UUID.randomUUID().toString().substring(0, 8);
        KafkaEndpoint endpoint = new KafkaEndpoint(BOOTSTRAP, prefix);
        AgentInterface kafkaIface = new AgentInterface(
                KafkaBindingConstants.PROTOCOL_BINDING, endpoint.toUrl(), null, KafkaBindingConstants.PROTOCOL_VERSION);
        AgentCard card = buildCard("equiv-agent", List.of(kafkaIface), false);

        try (TestCountdownAgentExecutor.HandlerBundle baselineBundle =
                     TestCountdownAgentExecutor.createHandlerBundle(new TestCountdownAgentExecutor());
             TestCountdownAgentExecutor.HandlerBundle kafkaBundle =
                     TestCountdownAgentExecutor.createHandlerBundle(new TestCountdownAgentExecutor());
             KafkaAgentServer server = new KafkaAgentServer(card, kafkaBundle.handler(), endpoint)) {

            server.start();
            ServerCallContext directCtx = new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of());

            // 1. Unary SendMessage equivalence
            EventKind directUnary = baselineBundle.handler().onMessageSend(
                    MessageSendParams.builder().message(userMessage("equiv-test")).build(), directCtx);
            assertInstanceOf(Task.class, directUnary);
            Task directTask = (Task) directUnary;

            Task kafkaTask;
            try (KafkaTransport transport = new KafkaTransport(card, kafkaIface, KafkaTransportConfig.builder().build())) {
                EventKind kafkaUnary = transport.sendMessage(
                        MessageSendParams.builder().message(userMessage("equiv-test")).build(), null);
                assertInstanceOf(Task.class, kafkaUnary);
                kafkaTask = (Task) kafkaUnary;

                assertEquals(directTask.status().state(), kafkaTask.status().state());
                assertEquals(directTask.artifacts().size(), kafkaTask.artifacts().size());
                assertEquals(
                        ((TextPart) directTask.artifacts().get(0).parts().get(0)).text(),
                        ((TextPart) kafkaTask.artifacts().get(0).parts().get(0)).text());

                // 2. Streaming countdown:3 equivalence
                List<StreamingEventKind> directEvents = collectPublisher(
                        baselineBundle.handler().onMessageSendStream(
                                MessageSendParams.builder().message(userMessage("countdown:3")).build(), directCtx));

                List<StreamingEventKind> kafkaEvents = new CopyOnWriteArrayList<>();
                CountDownLatch streamDone = new CountDownLatch(1);
                transport.sendMessageStreaming(
                        MessageSendParams.builder().message(userMessage("countdown:3")).build(),
                        evt -> {
                            kafkaEvents.add(evt);
                            if (evt instanceof TaskStatusUpdateEvent tsue && tsue.status().state().isFinal()) {
                                streamDone.countDown();
                            }
                        },
                        t -> streamDone.countDown(),
                        null);
                assertTrue(streamDone.await(15, TimeUnit.SECONDS));

                assertEquals(extractArtifactTexts(directEvents), extractArtifactTexts(kafkaEvents));
                assertEquals(extractStatusProgression(directEvents), extractStatusProgression(kafkaEvents));

                // 3. Error code equivalence (missing task -> -32001)
                A2AError directErr = assertThrows(
                        A2AError.class,
                        () -> baselineBundle.handler().onGetTask(new TaskQueryParams("missing-id"), directCtx));
                A2AClientException kafkaErr = assertThrows(
                        A2AClientException.class,
                        () -> transport.getTask(new TaskQueryParams("missing-id"), null));
                assertInstanceOf(A2AError.class, kafkaErr.getCause());
                assertEquals(directErr.getCode(), ((A2AError) kafkaErr.getCause()).getCode());
            }
        }
    }

    private static List<StreamingEventKind> collectPublisher(Flow.Publisher<StreamingEventKind> publisher)
            throws InterruptedException {
        List<StreamingEventKind> out = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamingEventKind item) {
                out.add(item);
            }

            @Override
            public void onError(Throwable t) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        assertTrue(done.await(15, TimeUnit.SECONDS));
        return out;
    }

    private static List<String> extractArtifactTexts(List<StreamingEventKind> events) {
        List<String> out = new ArrayList<>();
        for (StreamingEventKind e : events) {
            if (e instanceof TaskArtifactUpdateEvent a && !a.artifact().parts().isEmpty()) {
                out.add(((TextPart) a.artifact().parts().get(0)).text());
            }
        }
        return out;
    }

    private static List<TaskState> extractStatusProgression(List<StreamingEventKind> events) {
        List<TaskState> out = new ArrayList<>();
        for (StreamingEventKind e : events) {
            if (e instanceof TaskStatusUpdateEvent s) {
                out.add(s.status().state());
            }
        }
        return out;
    }

    private static int countRecords(String topic) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(props)) {
            TopicPartition tp = new TopicPartition(topic, 0);
            c.assign(Collections.singletonList(tp));
            c.seekToBeginning(Collections.singletonList(tp));
            int count = 0;
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> recs = c.poll(Duration.ofMillis(150));
                for (ConsumerRecord<String, String> ignored : recs) {
                    count++;
                }
                if (count > 0 && recs.isEmpty()) {
                    break;
                }
            }
            return count;
        }
    }
}
