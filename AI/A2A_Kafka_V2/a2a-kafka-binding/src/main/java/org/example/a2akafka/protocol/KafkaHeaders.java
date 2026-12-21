package org.example.a2akafka.protocol;

import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

import java.nio.charset.StandardCharsets;

/**
 * UTF-8 header helpers for Kafka records.
 */
public final class KafkaHeaders {

    private KafkaHeaders() {
    }

    public static void put(Headers headers, String key, String value) {
        if (value == null) {
            return;
        }
        headers.remove(key);
        headers.add(key, value.getBytes(StandardCharsets.UTF_8));
    }

    public static String get(Headers headers, String key) {
        Header h = headers.lastHeader(key);
        if (h == null || h.value() == null) {
            return null;
        }
        return new String(h.value(), StandardCharsets.UTF_8);
    }
}
