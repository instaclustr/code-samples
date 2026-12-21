package org.example.a2akafka;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Official a2a-java 1.6.0 {@link AgentExecutor} supporting:
 * <ul>
 *   <li>{@code countdown:<n>} — fast countdown emitting n artifacts then completing</li>
 *   <li>{@code slow-countdown:<n>} — 250ms per tick (for CancelTask / SubscribeToTask tests)</li>
 *   <li>any other input — echoes {@code Echo: <input>} as a completed task with an artifact</li>
 * </ul>
 */
class TestCountdownAgentExecutor implements AgentExecutor {

    private final Set<String> canceledTasks = ConcurrentHashMap.newKeySet();

    @Override
    public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
        String input = context.getUserInput();
        if (input == null) {
            input = "";
        }
        String taskId = context.getTaskId();

        if (input.startsWith("countdown:") || input.startsWith("slow-countdown:")) {
            boolean slow = input.startsWith("slow-countdown:");
            int count = Integer.parseInt(input.substring(input.indexOf(':') + 1).trim());
            emitter.submit();
            emitter.startWork();
            for (int i = count; i >= 1; i--) {
                if (canceledTasks.contains(taskId) || Thread.currentThread().isInterrupted()) {
                    emitter.cancel();
                    return;
                }
                emitter.addArtifact(
                        List.of(new TextPart("tick-" + i)),
                        "tick-" + i,
                        "Countdown tick " + i,
                        Map.of("tick", i));
                if (slow) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        emitter.cancel();
                        return;
                    }
                }
            }
            if (canceledTasks.contains(taskId)) {
                emitter.cancel();
                return;
            }
            Message done = emitter.newAgentMessage(List.of(new TextPart("Liftoff!")), Map.of());
            emitter.complete(done);
            return;
        }

        emitter.submit();
        emitter.startWork();
        emitter.addArtifact(List.of(new TextPart("Echo: " + input)), "echo", "Echo result", Map.of());
        Message done = emitter.newAgentMessage(List.of(new TextPart("Echo: " + input)), Map.of());
        emitter.complete(done);
    }

    @Override
    public void cancel(RequestContext context, AgentEmitter emitter) throws A2AError {
        canceledTasks.add(context.getTaskId());
        emitter.cancel();
    }

    static HandlerBundle createHandlerBundle(AgentExecutor executor) {
        InMemoryTaskStore taskStore = new InMemoryTaskStore();
        MainEventBus eventBus = new MainEventBus();
        InMemoryQueueManager queueManager = new InMemoryQueueManager(taskStore, eventBus);
        InMemoryPushNotificationConfigStore pushStore = new InMemoryPushNotificationConfigStore();
        MainEventBusProcessor busProcessor = new MainEventBusProcessor(
                eventBus, taskStore, org.a2aproject.sdk.server.tasks.PushNotificationSender.NOOP, queueManager);
        busProcessor.start();

        ExecutorService exec = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "a2a-test-exec");
            t.setDaemon(true);
            return t;
        });
        ExecutorService consumerExec = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "a2a-test-consumer");
            t.setDaemon(true);
            return t;
        });

        DefaultRequestHandler handler = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushStore)
                .mainEventBusProcessor(busProcessor)
                .executor(exec)
                .eventConsumerExecutor(consumerExec)
                .pushNotificationsEnabled(false)
                .authorizationRequired(false)
                .build();

        return new HandlerBundle(handler, exec, consumerExec);
    }

    record HandlerBundle(
            DefaultRequestHandler handler,
            ExecutorService executor,
            ExecutorService consumerExecutor) implements AutoCloseable {
        @Override
        public void close() {
            executor.shutdownNow();
            consumerExecutor.shutdownNow();
        }
    }
}
