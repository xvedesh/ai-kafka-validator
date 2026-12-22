package com.analysis.ai.rag;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.nio.file.Path;
import java.util.List;

/**
 * The analyzer's retrieval is keyword overlap (no embeddings, no model). These checks pin its
 * ranking contract so the opt-in LLM prompt receives deterministic, relevant context.
 */
public class RetrievalServiceTest {

    private static final List<ProjectChunk> CHUNKS = List.of(
            new ProjectChunk("server/kafkaPublisher.js", "const { Kafka, logLevel } = require('kafkajs');", 1, 40,
                    "function buildEntityEvent(eventType, entityType, entityId, payload) { timestamp producer.send topic }"),
            new ProjectChunk("server/index.js", "registerEntityRoutes", 300, 340,
                    "server.post(basePath ... validateRelationship ... publishEntityEvent transaction"),
            new ProjectChunk("README.md", "Kafka Event Validation", 277, 330,
                    "Kafka validation is not based on first message in topic. eventType entityType payload"),
            new ProjectChunk("docs/unrelated.md", "Release notes", 1, 10, "nothing relevant here"));

    private final RetrievalService service = new RetrievalService(CHUNKS);

    @Test
    public void ranksPathAndTitleMatchesAboveBodyOnlyMatches() {
        List<ProjectChunk> result = service.retrieve("kafkaPublisher buildEntityEvent timestamp", 3);
        Assert.assertFalse(result.isEmpty());
        Assert.assertEquals(result.get(0).path(), "server/kafkaPublisher.js");
        Assert.assertTrue(result.stream().noneMatch(chunk -> chunk.path().equals("docs/unrelated.md")),
                "chunks without any token overlap must never be returned");
    }

    @Test
    public void respectsTheLimitAndIsDeterministic() {
        List<ProjectChunk> first = service.retrieve("kafka eventType topic transaction", 2);
        List<ProjectChunk> second = service.retrieve("kafka eventType topic transaction", 2);
        Assert.assertEquals(first.size(), 2);
        Assert.assertEquals(first, second);
    }

    @Test
    public void stopWordsAndSingleCharactersProduceNoResults() {
        Assert.assertTrue(service.retrieve("how does the framework work", 5).isEmpty());
        Assert.assertTrue(service.retrieve("a b c", 5).isEmpty());
    }

    @Test
    public void knowledgeBaseExcludesDependenciesAndBuildOutput() throws Exception {
        List<ProjectChunk> chunks = new ProjectKnowledgeBase(Path.of("").toAbsolutePath().normalize()).load();
        Assert.assertFalse(chunks.isEmpty());
        Assert.assertTrue(chunks.stream().noneMatch(chunk -> chunk.path().startsWith("server/node_modules/")
                        || chunk.path().startsWith("target/")),
                "node_modules and target must not be indexed");
        Assert.assertTrue(chunks.stream().anyMatch(chunk -> chunk.path().equals("server/kafkaPublisher.js")));
    }
}
