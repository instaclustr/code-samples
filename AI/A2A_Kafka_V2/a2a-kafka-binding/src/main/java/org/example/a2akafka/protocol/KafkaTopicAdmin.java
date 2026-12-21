package org.example.a2akafka.protocol;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TopicExistsException;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Helper to create the A2A Kafka topics defined in spec §4.
 */
public final class KafkaTopicAdmin {

    private KafkaTopicAdmin() {
    }

    public static void ensureAgentTopics(String bootstrapServers, KafkaEndpoint endpoint, Map<String, Object> extraProps) {
        NewTopic requests = new NewTopic(endpoint.requestsTopic(), 1, (short) 1)
                .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(KafkaBindingConstants.REQUESTS_RETENTION_MS)));
        NewTopic updates = new NewTopic(endpoint.updatesTopic(), 1, (short) 1)
                .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(KafkaBindingConstants.UPDATES_RETENTION_MS)));
        NewTopic cards = new NewTopic(endpoint.agentCardsTopic(), 1, (short) 1)
                .configs(Map.of(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT));
        createTopicsIfMissing(bootstrapServers, List.of(requests, updates, cards), extraProps);
    }

    public static void ensureReplyTopic(String bootstrapServers, String replyTopic, Map<String, Object> extraProps) {
        NewTopic reply = new NewTopic(replyTopic, 1, (short) 1)
                .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(KafkaBindingConstants.REPLIES_RETENTION_MS)));
        createTopicsIfMissing(bootstrapServers, List.of(reply), extraProps);
    }

    private static void createTopicsIfMissing(String bootstrapServers, List<NewTopic> topics, Map<String, Object> extraProps) {
        Properties props = new Properties();
        if (extraProps != null) {
            props.putAll(extraProps);
        }
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        try (AdminClient admin = AdminClient.create(props)) {
            admin.createTopics(topics).values().forEach((name, future) -> {
                try {
                    future.get(15, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof TopicExistsException)) {
                        throw new IllegalStateException("Failed to create Kafka topic " + name, e.getCause());
                    }
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to create Kafka topic " + name, e);
                }
            });
        }
    }
}
