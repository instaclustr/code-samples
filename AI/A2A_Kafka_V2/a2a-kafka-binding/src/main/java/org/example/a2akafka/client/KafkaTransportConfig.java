package org.example.a2akafka.client;

import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Configuration for {@link KafkaTransport}.
 */
public class KafkaTransportConfig extends ClientTransportConfig<KafkaTransport> {

    private final String clientId;
    private final Duration requestTimeout;
    private final Duration streamingIdleTimeout;
    private final boolean autoCreateReplyTopic;
    private final Map<String, Object> kafkaProperties;

    public KafkaTransportConfig(
            String clientId,
            Duration requestTimeout,
            Duration streamingIdleTimeout,
            boolean autoCreateReplyTopic,
            Map<String, Object> kafkaProperties) {
        this.clientId = (clientId == null || clientId.isBlank()) ? UUID.randomUUID().toString() : clientId;
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(30);
        this.streamingIdleTimeout = streamingIdleTimeout != null ? streamingIdleTimeout : Duration.ofSeconds(60);
        this.autoCreateReplyTopic = autoCreateReplyTopic;
        this.kafkaProperties = kafkaProperties == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new HashMap<>(kafkaProperties));
    }

    public static KafkaTransportConfigBuilder builder() {
        return new KafkaTransportConfigBuilder();
    }

    public String getClientId() {
        return clientId;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public Duration getStreamingIdleTimeout() {
        return streamingIdleTimeout;
    }

    public boolean isAutoCreateReplyTopic() {
        return autoCreateReplyTopic;
    }

    public Map<String, Object> getKafkaProperties() {
        return kafkaProperties;
    }
}
