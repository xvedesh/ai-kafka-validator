package com.contract;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Versioned replay file. The evaluator only ever receives {@link #capture()}; {@link #expected()} is the label
 * that the replay suite compares the verdict against, so a fixture cannot steer its own verdict.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplayFixture(String fixtureVersion, String scenario, String description, JsonNode domainSemantics,
                            JsonNode provenance, Expected expected, ChainCapture capture) {

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .enable(SerializationFeature.INDENT_OUTPUT);

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Expected(String status, ContractReason reason, List<String> evidence, String pointer) {
    }

    public static ReplayFixture read(Path path) throws IOException {
        ReplayFixture fixture = MAPPER.readValue(Files.readAllBytes(path), ReplayFixture.class);
        if (fixture.capture() == null) {
            throw new IOException("Replay file has no 'capture' section: " + path);
        }
        return fixture;
    }

    public void write(Path path) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        MAPPER.writeValue(path.toFile(), this);
    }
}
