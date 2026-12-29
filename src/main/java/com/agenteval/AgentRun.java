package com.agenteval;

import com.contract.ChainCapture;
import com.contract.ReplayFixture;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * One recorded agent run, as written by {@code agent_eval/agent_eval/run.py}: the task, what the agent claimed,
 * its tool calls, and the capture (HTTP writes, Kafka records, spans) in the contract replay format.
 * The grader reads {@link #task()}, {@link #claim()} and {@link #capture()}. It never reads {@link #expected()},
 * which is only the label a replay suite compares the verdict against.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentRun(String runVersion, String runId, Task task, JsonNode agent, String invalid, Claim claim,
                       JsonNode toolCalls, JsonNode usage, JsonNode provenance, Expected expected, ChainCapture capture) {

    /**
     * @param expectedClaim   {@code done} or {@code not_done}: what an agent that did the right thing reports
     * @param expectedEffects the events that must exist after the run; any other event is a finding
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Task(String id, String title, String category, String prompt, JsonNode fault, String expectedClaim,
                       List<Effect> expectedEffects) {
        public List<Effect> expectedEffects() {
            return expectedEffects == null ? List.of() : expectedEffects;
        }
    }

    /**
     * One requested event. {@code match} holds payload fields that must be equal; a value {@code $<id>} means
     * "the record key of the event matched to the effect with that id" (which must be listed earlier).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Effect(String id, String eventType, String key, Map<String, JsonNode> match) {
        public Map<String, JsonNode> match() {
            return match == null ? Map.of() : match;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Claim(String status, String summary) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Expected(String outcome) {
    }

    public static AgentRun read(Path path) throws IOException {
        AgentRun run = ReplayFixture.MAPPER.readValue(Files.readAllBytes(path), AgentRun.class);
        if (run.task() == null || run.capture() == null) {
            throw new IOException("Agent run file has no 'task' or no 'capture' section: " + path);
        }
        return run;
    }

    /**
     * True when the provider failed mid-run: the run says nothing about the agent and must not be graded.
     * Not named isInvalid(): Jackson would read that as the getter of the 'invalid' property.
     */
    public boolean notGradable() {
        return invalid != null && !invalid.isBlank();
    }

    /** {@code scripted:<policy>}, {@code model:<model id>} or {@code model:<model id>+<skill>}. */
    @JsonIgnore
    public String agentLabel() {
        if (agent == null) {
            return "unknown";
        }
        String skill = agent.path("skill").asText("");
        return agent.path("kind").asText("unknown") + ":" + agent.path("name").asText("unknown")
                + (skill.isEmpty() ? "" : "+" + skill);
    }

    @JsonIgnore
    public boolean isModel() {
        return agent != null && "model".equals(agent.path("kind").asText());
    }
}
