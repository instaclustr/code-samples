package org.example.a2akafka.client;

import org.a2aproject.sdk.client.transport.spi.ClientTransportProvider;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.example.a2akafka.protocol.KafkaBindingConstants;

/**
 * ServiceLoader-registered {@link ClientTransportProvider} for the A2A-over-Kafka v2 binding.
 */
public class KafkaTransportProvider implements ClientTransportProvider<KafkaTransport, KafkaTransportConfig> {

    @Override
    public KafkaTransport create(
            KafkaTransportConfig clientTransportConfig,
            AgentCard agentCard,
            AgentInterface agentInterface) throws A2AClientException {
        return new KafkaTransport(agentCard, agentInterface, clientTransportConfig);
    }

    @Override
    public boolean supportsTenantRouting() {
        return true;
    }

    @Override
    public String getTransportProtocol() {
        return KafkaBindingConstants.PROTOCOL_BINDING;
    }

    @Override
    public Class<KafkaTransport> getTransportProtocolClass() {
        return KafkaTransport.class;
    }
}
