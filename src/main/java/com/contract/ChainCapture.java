package com.contract;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * Everything one client -> account -> transaction chain produced: the HTTP outcomes, the Kafka records for the
 * chain's keys, and the span-shaped trace records. This is the replay unit: a live run writes it, the offline
 * replay reads it, and both go through the same {@link ChainContractEvaluator}.
 *
 * @param topics logical entity (CLIENT/ACCOUNT/TRANSACTION) to topic name
 * @param chain  ids of the chain: clientId, accountId, transactionId
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChainCapture(Map<String, String> topics, Map<String, String> chain, List<HttpOutcome> http,
                           List<CapturedEvent> events, List<JsonNode> spans) {

    public List<JsonNode> spans() {
        return spans == null ? List.of() : spans;
    }
}
