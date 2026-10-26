/* Licensed under MIT 2026. */
package edu.kit.kastel.sdq.lissa.ratlr.preprocessor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import edu.kit.kastel.sdq.lissa.ratlr.configuration.ModuleConfiguration;
import edu.kit.kastel.sdq.lissa.ratlr.context.ContextStore;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.Artifact;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.Element;

/**
 * Offline evaluation (no LLM calls) of code_structural against the previous code_chunking on a Java corpus.
 * Run with {@code -Dsmarttrace.eval.corpus=/path/to/java/project}; skipped otherwise.
 */
class StructuralEvaluationTest {
    @Test
    void comparePoliciesOnRepresentativeFixture() {
        var artifacts = List.of(new Artifact("ImageProvider.java", "source code", """
                class ImageProvider {
                  Object storage;
                  Object log;
                  ImageProvider(Object storage) { this.storage = storage; }
                  Object getStorage() { return storage; }
                }
                """));
        var current = new CodeStructuralPreprocessor(
                        new ModuleConfiguration("code_structural", Map.of("max_tokens", "512")), new ContextStore())
                .preprocess(artifacts);
        comparePolicies(artifacts, current);
        assertEquals(2, current.stream().filter(Element::isCompare).count());
    }

    private static void comparePolicies(List<Artifact> artifacts, List<Element> current) {
        var baseline = new LegacyStructuralV1Preprocessor(
                        new ModuleConfiguration("code_structural", Map.of("max_tokens", "512")), new ContextStore())
                .preprocess(artifacts);
        var oldUnits = baseline.stream()
                .filter(e -> e.getCodeMetadata() != null)
                .collect(Collectors.toMap(e -> e.getCodeMetadata().logicalKey(), e -> e));
        var newUnits = current.stream()
                .filter(e -> e.getCodeMetadata() != null)
                .collect(Collectors.toMap(e -> e.getCodeMetadata().logicalKey(), e -> e));
        int retained = 0;
        int removed = 0;
        for (var e : baseline) {
            var m = e.getCodeMetadata();
            if (m == null) continue;
            var after = newUnits.get(m.logicalKey());
            if (!m.kind().equals("fragment")) {
                assertTrue(after != null, "declaration missing: " + m.logicalKey());
                assertEquals(m.text(), after.getCodeMetadata().text());
                assertEquals(m.location(), after.getCodeMetadata().location());
                assertEquals(m.selectionRange(), after.getCodeMetadata().selectionRange());
                assertEquals(e.getParent().getIdentifier(), after.getParent().getIdentifier());
            }
            if (!e.isCompare()) continue;
            if (after != null && after.isCompare()) {
                retained++;
                assertEquals(e.getContent(), after.getContent());
            } else {
                removed++;
                var context = after == null ? newUnits.get(m.originLogicalKey()) : after;
                assertTrue(context != null, "removed fragment must retain its original declaration");
                assertEquals(
                        CodeMetadata.Role.EXCLUDED, context.getCodeMetadata().role());
                assertEquals(
                        "NOT_CALLABLE",
                        context.getCodeMetadata().diagnostics().getFirst().code());
            }
        }
        for (var e : current.stream().filter(Element::isCompare).toList()) {
            assertTrue(oldUnits.get(e.getCodeMetadata().logicalKey()).isCompare());
        }
        assertEquals(current.stream().filter(Element::isCompare).count(), retained);
        System.out.printf(
                "POLICY v1=%d v2=%d retained=%d removed=%d declarationsPreserved=true%n",
                baseline.stream().filter(Element::isCompare).count(), retained, retained, removed);
    }

    @Test
    void evaluateCorpus() throws Exception {
        String corpus = System.getProperty("smarttrace.eval.corpus");
        assumeTrue(corpus != null, "smarttrace.eval.corpus not set");
        Path root = Path.of(corpus);
        List<Artifact> artifacts = new ArrayList<>();
        try (var files = Files.walk(root)) {
            for (Path file :
                    files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                artifacts.add(new Artifact(root.relativize(file).toString(), "source code", Files.readString(file)));
            }
        }
        long bytes = artifacts.stream()
                .mapToLong(a -> a.getOriginalContent().length())
                .sum();

        long t0 = System.nanoTime();
        var structural = new CodeStructuralPreprocessor(
                        new ModuleConfiguration("code_structural", Map.of("max_tokens", "512")), new ContextStore())
                .preprocess(artifacts);
        long structuralMs = (System.nanoTime() - t0) / 1_000_000;
        comparePolicies(artifacts, structural);

        t0 = System.nanoTime();
        var chunks = new CodeChunkingPreprocessor(
                        new ModuleConfiguration("code_chunking", Map.of("language", "JAVA", "chunk_size", "300")),
                        new ContextStore())
                .preprocess(artifacts);
        long chunkMs = (System.nanoTime() - t0) / 1_000_000;

        var units = structural.stream().filter(e -> e.getCodeMetadata() != null).toList();
        var comparable = units.stream().filter(Element::isCompare).toList();
        var oldComparable = chunks.stream().filter(Element::isCompare).toList();
        for (var element : comparable) {
            var m = element.getCodeMetadata();
            if (m.kind().equals("fragment")) {
                var parent = element.getParent().getCodeMetadata();
                assertTrue(List.of("method", "constructor").contains(parent.kind()));
                assertEquals(parent.logicalKey(), m.originLogicalKey());
                assertEquals(CodeMetadata.Role.CONTAINER, parent.role());
            } else {
                assertTrue(List.of("method", "constructor").contains(m.kind()), m.logicalKey());
            }
        }
        units.stream()
                .filter(e -> e.getCodeMetadata().artifactPath().endsWith("/ImageProvider.java"))
                .forEach(e -> System.out.printf(
                        "EVAL ImageProvider: %s %s %s%n",
                        e.getCodeMetadata().kind(),
                        e.getCodeMetadata().name(),
                        e.getCodeMetadata().role()));
        int exact = 0;
        for (var unit : units) {
            var m = unit.getCodeMetadata();
            String content = artifactContent(artifacts, m.artifactPath());
            if (slice(content, m.location()).equals(m.text())) {
                exact++;
            }
        }
        assertEquals(units.size(), exact, "every unit range must reproduce its text");

        var statuses = units.stream()
                .collect(Collectors.groupingBy(e -> e.getCodeMetadata().status(), Collectors.counting()));
        var roles = units.stream()
                .collect(Collectors.groupingBy(e -> e.getCodeMetadata().role(), Collectors.counting()));
        var kinds = comparable.stream()
                .collect(Collectors.groupingBy(e -> e.getCodeMetadata().kind(), Collectors.counting()));
        long structuralChars = comparable.stream()
                .mapToLong(e -> e.getCodeMetadata().text().length())
                .sum();
        long oldChars =
                oldComparable.stream().mapToLong(e -> e.getContent().length()).sum();
        var sizes = comparable.stream()
                .mapToInt(e -> CodeStructuralPreprocessor.estimateTokens(
                        e.getCodeMetadata().text()))
                .sorted()
                .toArray();
        var oldSizes = oldComparable.stream()
                .mapToInt(e -> CodeStructuralPreprocessor.estimateTokens(e.getContent()))
                .sorted()
                .toArray();
        long excludedChars = units.stream()
                .filter(e -> e.getCodeMetadata().role() == CodeMetadata.Role.EXCLUDED)
                .mapToLong(e -> e.getCodeMetadata().text().length())
                .sum();
        // Coverage of source characters by comparable units (header/containers excluded).
        System.out.printf(
                "EVAL files=%d chars=%d%n"
                        + "EVAL structural: units=%d comparable=%d roles=%s statuses=%s kinds=%s%n"
                        + "EVAL structural: comparableChars=%d (%.1f%% of source) excludedChars=%d tokens p50=%d p90=%d max=%d parseMs=%d%n"
                        + "EVAL chunking: comparable=%d chars=%d tokens p50=%d p90=%d max=%d ms=%d%n"
                        + "EVAL candidatePairsFactor(structural/chunking, per source element)=%.3f%n",
                artifacts.size(),
                bytes,
                units.size(),
                comparable.size(),
                roles,
                statuses,
                kinds,
                structuralChars,
                100.0 * structuralChars / bytes,
                excludedChars,
                percentile(sizes, 50),
                percentile(sizes, 90),
                sizes.length == 0 ? 0 : sizes[sizes.length - 1],
                structuralMs,
                oldComparable.size(),
                oldChars,
                percentile(oldSizes, 50),
                percentile(oldSizes, 90),
                oldSizes.length == 0 ? 0 : oldSizes[oldSizes.length - 1],
                chunkMs,
                (double) comparable.size() / oldComparable.size());
    }

    private static int percentile(int[] sorted, int p) {
        return sorted.length == 0 ? 0 : sorted[Math.min(sorted.length - 1, sorted.length * p / 100)];
    }

    private static String artifactContent(List<Artifact> artifacts, String path) {
        return artifacts.stream()
                .filter(a -> a.getIdentifier().equals(path))
                .findFirst()
                .orElseThrow()
                .getOriginalContent();
    }

    private static String slice(String text, CodeMetadata.Range range) {
        return text.substring(offset(text, range.start()), offset(text, range.end()));
    }

    private static int offset(String text, CodeMetadata.Position position) {
        int line = 0;
        int index = 0;
        while (line < position.line()) {
            char c = text.charAt(index++);
            if (c == '\n' || (c == '\r' && (index >= text.length() || text.charAt(index) != '\n'))) {
                line++;
            }
        }
        return index + position.character();
    }
}
