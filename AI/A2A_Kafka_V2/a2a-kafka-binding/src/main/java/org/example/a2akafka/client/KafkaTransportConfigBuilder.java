package org.example.a2akafka.client;

import org.a2aproject.sdk.client.transport.spi.ClientTransportConfigBuilder;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Builder for {@link KafkaTransportConfig}.
 */
public class KafkaTransportConfigBuilder
        extends ClientTransportConfigBuilder<KafkaTransportConfig, KafkaTransportConfigBuilder> {

    private String clientId;
    private Duration requestTimeout = Duration.ofSeconds(30);
    private Duration streamingIdleTimeout = Duration.ofSeconds(60);
    private boolean autoCreateReplyTopic = true;
    private final Map<String, Object> kafkaProperties = new HashMap<>();

    public KafkaTransportConfigBuilder clientId(String clientId) {
        this.clientId = clientId;
        return this;
    }

    public KafkaTransportConfigBuilder requestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        return this;
    }

    public KafkaTransportConfigBuilder streamingIdleTimeout(Duration streamingIdleTimeout) {
        this.streamingIdleTimeout = streamingIdleTimeout;
        return this;
    }

    public KafkaTransportConfigBuilder autoCreateReplyTopic(boolean autoCreateReplyTopic) {
        this.autoCreateReplyTopic = autoCreateReplyTopic;
        return this;
    }

    public KafkaTransportConfigBuilder kafkaProperty(String key, Object value) {
        this.kafkaProperties.put(key, value);
        return this;
    }

    public KafkaTransportConfigBuilder kafkaProperties(Map<String, Object> props) {
        if (props != null) {
            this.kafkaProperties.putAll(props);
        }
        return this;
    }

    @Override
    public KafkaTransportConfig build() {
        KafkaTransportConfig config = new KafkaTransportConfig(
                clientId,
                requestTimeout,
                streamingIdleTimeout,
                autoCreateReplyTopic,
                kafkaProperties);
        if (this.interceptors != null) {
            config.setInterceptors(this.interceptors);
        }
        return config;
    }
}
