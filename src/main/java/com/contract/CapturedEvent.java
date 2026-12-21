package com.contract;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/** One Kafka record as consumed: coordinates, headers (UTF-8) and the parsed JSON value. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CapturedEvent(String topic, int partition, long offset, String key, Map<String, String> headers,
                            JsonNode value) {

    @JsonIgnore
    public String ref() {
        return topic + "/" + partition + "@" + offset;
    }

    @JsonIgnore
    public String text(String field) {
        JsonNode node = value == null ? null : value.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }

    @JsonIgnore
    public String header(String name) {
        return headers == null ? null : headers.get(name);
    }
}
