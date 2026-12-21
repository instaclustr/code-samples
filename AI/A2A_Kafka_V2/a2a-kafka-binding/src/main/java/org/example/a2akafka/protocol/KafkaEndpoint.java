package org.example.a2akafka.protocol;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Parsed representation of an A2A Kafka AgentInterface URL:
 * {@code kafka://<bootstrap-list>/<agent-topic-prefix>} (spec §3.2–3.4).
 */
public record KafkaEndpoint(String bootstrapServers, String topicPrefix) {

    private static final String SCHEME = "kafka://";
    private static final Pattern PREFIX_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Pattern HOST_PORT_PATTERN = Pattern.compile("^[^:/\\s]+:\\d+$");

    public KafkaEndpoint {
        Objects.requireNonNull(bootstrapServers, "bootstrapServers must not be null");
        Objects.requireNonNull(topicPrefix, "topicPrefix must not be null");
        if (bootstrapServers.isBlank()) {
            throw new IllegalArgumentException("bootstrapServers must not be blank");
        }
        for (String entry : bootstrapServers.split(",")) {
            String trimmed = entry.trim();
            if (!HOST_PORT_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalArgumentException("Invalid bootstrap server entry (expected host:port): " + entry);
            }
        }
        if (!PREFIX_PATTERN.matcher(topicPrefix).matches()) {
            throw new IllegalArgumentException("Invalid topic prefix (must match [A-Za-z0-9._-]+): " + topicPrefix);
        }
    }

    public static KafkaEndpoint parse(String url) {
        if (url == null || !url.startsWith(SCHEME)) {
            throw new IllegalArgumentException("Kafka endpoint URL must start with 'kafka://': " + url);
        }
        String remainder = url.substring(SCHEME.length());
        int queryIdx = remainder.indexOf('?');
        if (queryIdx >= 0) {
            throw new IllegalArgumentException("Query parameters are not supported in Kafka endpoint URL: " + url);
        }
        int slashIdx = remainder.indexOf('/');
        if (slashIdx <= 0 || slashIdx == remainder.length() - 1) {
            throw new IllegalArgumentException("Kafka endpoint URL must have format kafka://<bootstrap-list>/<prefix>: " + url);
        }
        String bootstrap = remainder.substring(0, slashIdx).trim();
        String prefix = remainder.substring(slashIdx + 1).trim();
        if (prefix.contains("/")) {
            throw new IllegalArgumentException("Kafka endpoint topic prefix must not contain '/': " + url);
        }
        return new KafkaEndpoint(bootstrap, prefix);
    }

    public String toUrl() {
        return SCHEME + bootstrapServers + "/" + topicPrefix;
    }

    public String requestsTopic() {
        return KafkaBindingConstants.requestsTopic(topicPrefix);
    }

    public String repliesTopic(String clientId) {
        return KafkaBindingConstants.repliesTopic(topicPrefix, clientId);
    }

    public String updatesTopic() {
        return KafkaBindingConstants.updatesTopic(topicPrefix);
    }

    public String agentCardsTopic() {
        return KafkaBindingConstants.agentCardsTopic(topicPrefix);
    }
}
