/* Licensed under MIT 2025-2026. */
package edu.kit.kastel.sdq.lissa.ratlr.e2e;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import edu.kit.kastel.sdq.lissa.ratlr.Evaluation;

class MockPipelineE2ETest {

    @Test
    void testMockPipelineRuns(@TempDir Path directory) throws Exception {
        var mapper = new ObjectMapper();
        var config =
                mapper.readValue(Path.of("src/test/resources/warc/config.json").toFile(), ObjectNode.class);
        config.put("cache_dir", directory.resolve("cache").toString());
        config.putObject("embedding_creator").put("name", "mock").putObject("args");
        config.putObject("classifier").put("name", "mock").putObject("args");
        var configFile = directory.resolve("config-mock.json");
        mapper.writeValue(configFile.toFile(), config);

        var outputDirectory = directory.resolve("results");
        var links = new Evaluation(configFile, outputDirectory).run();
        Assertions.assertFalse(links.isEmpty(), "The mock classifier links every retrieved candidate");
        try (var files = Files.list(outputDirectory)) {
            var names = files.map(path -> path.getFileName().toString()).toList();
            Assertions.assertTrue(names.stream().anyMatch(name -> name.startsWith("results-") && name.endsWith(".md")));
            Assertions.assertTrue(
                    names.stream().anyMatch(name -> name.startsWith("traceLinks-") && name.endsWith(".csv")));
        }
    }
}
