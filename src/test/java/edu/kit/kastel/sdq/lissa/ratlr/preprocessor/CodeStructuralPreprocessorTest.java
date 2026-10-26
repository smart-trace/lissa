/* Licensed under MIT 2026. */
package edu.kit.kastel.sdq.lissa.ratlr.preprocessor;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import edu.kit.kastel.sdq.lissa.ratlr.configuration.ModuleConfiguration;
import edu.kit.kastel.sdq.lissa.ratlr.context.ContextStore;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.Artifact;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Position;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Range;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Role;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Status;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.Element;

class CodeStructuralPreprocessorTest {
    private static final String SIMPLE = """
            package demo;

            import java.util.List;

            /** Doc A. */
            public class A {
              private int x = 1;

              /** Builds. */
              @Deprecated
              A() {}

              int sum(int a) {
                return a + 1;
              }

              int sum(long a) {
                return (int) a;
              }

              static { System.out.println("init"); }

              interface Marker {}

              enum Color { RED, GREEN }

              record P(int v) {
                P { if (v < 0) throw new IllegalArgumentException(); }
              }
            }
            """;

    private static List<Element> run(String path, String content, int maxTokens) {
        var preprocessor = new CodeStructuralPreprocessor(
                new ModuleConfiguration("code_structural", Map.of("max_tokens", String.valueOf(maxTokens))),
                new ContextStore());
        return preprocessor.preprocess(List.of(new Artifact(path, "source code", content)));
    }

    /** Independent LSP-style conversion: lines split on CRLF, LF or CR; columns in UTF-16. */
    private static int offset(String text, Position position) {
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

    private static void assertInvariants(String original, List<Element> elements) {
        var ids = new HashSet<String>();
        var byId = elements.stream().collect(Collectors.toMap(Element::getIdentifier, e -> e, (a, b) -> {
            fail("Duplicate identifier " + a.getIdentifier());
            return a;
        }));
        for (Element element : elements) {
            assertTrue(ids.add(element.getIdentifier()));
            if (element.getParent() != null) {
                assertSame(byId.get(element.getParent().getIdentifier()), element.getParent());
            }
            var metadata = element.getCodeMetadata();
            if (metadata == null) {
                continue;
            }
            Range r = metadata.location();
            String slice = original.substring(offset(original, r.start()), offset(original, r.end()));
            assertEquals(metadata.text(), slice, metadata.logicalKey());
            if (metadata.selectionRange() != null) {
                assertTrue(r.contains(metadata.selectionRange()));
                String selected = original.substring(
                        offset(original, metadata.selectionRange().start()),
                        offset(original, metadata.selectionRange().end()));
                assertEquals(metadata.name().split(",")[0], selected);
            }
            assertEquals(metadata.role() == Role.COMPARABLE, element.isCompare());
        }
    }

    private static Element byKey(List<Element> elements, String suffix) {
        var matches = elements.stream()
                .filter(e -> e.getCodeMetadata() != null)
                .filter(e -> e.getCodeMetadata().logicalKey().endsWith(suffix))
                .toList();
        assertEquals(1, matches.size(), suffix + " in " + keys(elements));
        return matches.get(0);
    }

    private static List<String> keys(List<Element> elements) {
        return elements.stream()
                .filter(e -> e.getCodeMetadata() != null)
                .map(e -> e.getCodeMetadata().logicalKey())
                .toList();
    }

    @Test
    void extractsJavaDeclarationsWithExactRanges() {
        var elements = run("src/demo/A.java", SIMPLE, 512);
        assertInvariants(SIMPLE, elements);

        var type = byKey(elements, "#class:A");
        assertEquals(Role.CONTAINER, type.getCodeMetadata().role());
        assertEquals("demo.A", type.getCodeMetadata().qualifiedName());
        assertTrue(type.getCodeMetadata().text().startsWith("/** Doc A. */"));

        var constructor = byKey(elements, "#class:A/constructor:A()");
        assertEquals(Role.COMPARABLE, constructor.getCodeMetadata().role());
        assertEquals(
                "/** Builds. */\n  @Deprecated\n  A() {}",
                constructor.getCodeMetadata().text());
        assertEquals("A", constructor.getCodeMetadata().name());
        assertSame(type, constructor.getParent());

        // Overloads are distinguished syntactically.
        assertEquals(
                "sum",
                byKey(elements, "#class:A/method:sum(int)").getCodeMetadata().name());
        assertNotNull(byKey(elements, "#class:A/method:sum(long)"));
        assertNotNull(byKey(elements, "#class:A/field:x"));
        assertNotNull(byKey(elements, "#class:A/initializer:static"));

        // Empty types are context; types with members remain containers.
        assertEquals(
                Role.EXCLUDED,
                byKey(elements, "#class:A/interface:Marker").getCodeMetadata().role());
        assertEquals(
                Role.CONTAINER,
                byKey(elements, "#class:A/enum:Color").getCodeMetadata().role());
        assertNotNull(byKey(elements, "#class:A/enum:Color/enum_constant:RED"));
        assertEquals(
                Role.CONTAINER,
                byKey(elements, "#class:A/record:P").getCodeMetadata().role());
        assertNotNull(byKey(elements, "#class:A/record:P/constructor:P(compact)"));

        var header = byKey(elements, "#header");
        assertEquals(Role.EXCLUDED, header.getCodeMetadata().role());
        assertEquals(
                "package demo;\n\nimport java.util.List;",
                header.getCodeMetadata().text());
    }

    @Test
    void enrichedContentDoesNotAlterOriginalSnippet() {
        var elements = run("src/demo/A.java", SIMPLE, 512);
        var method = byKey(elements, "#class:A/method:sum(int)");
        assertTrue(method.getContent().startsWith("// File: src/demo/A.java\n// Unit: method demo.A.sum"));
        assertEquals(
                "int sum(int a) {\n    return a + 1;\n  }",
                method.getCodeMetadata().text());
    }

    @Test
    void identicalTextKeepsIndependentLocations() {
        String code = "class A {\n  void m() {}\n  void m() {}\n}\n";
        var elements = run("A.java", code, 512);
        assertInvariants(code, elements);
        var first = byKey(elements, "#class:A/method:m()");
        var second = byKey(elements, "#class:A/method:m()~2");
        assertEquals(first.getCodeMetadata().text(), second.getCodeMetadata().text());
        assertEquals(1, first.getCodeMetadata().location().start().line());
        assertEquals(2, second.getCodeMetadata().location().start().line());
    }

    @Test
    void handlesCrlfUnicodeAndMissingFinalNewline() {
        String code =
                "class \u00c1 {\r\n  String s = \"\uD83D\uDE00\"; int \u00e9\u00e9() { return 1; }\r\n  void m() {}\r\n}";
        var elements = run("U.java", code, 512);
        assertInvariants(code, elements);
        var method = byKey(elements, "#class:\u00c1/method:m()");
        assertEquals(2, method.getCodeMetadata().location().start().line());
        var accented = byKey(elements, "#class:\u00c1/method:\u00e9\u00e9()");
        // The emoji takes two UTF-16 units: the column must count them.
        assertEquals(
                code.split("\r\n")[1].indexOf("int \u00e9\u00e9()"),
                accented.getCodeMetadata().location().start().character());
        assertFalse(method.getCodeMetadata().text().contains("\n"));
        assertTrue(byKey(elements, "#class:\u00c1/field:s")
                .getCodeMetadata()
                .text()
                .contains("\uD83D\uDE00"));
    }

    @Test
    void lineCommentOfPreviousMemberIsNotAttached() {
        String code = "class A {\n  int a; // trailing\n  /** doc */\n  void m() {}\n}\n";
        var elements = run("A.java", code, 512);
        assertInvariants(code, elements);
        assertEquals("int a;", byKey(elements, "field:a").getCodeMetadata().text());
        assertEquals(
                "/** doc */\n  void m() {}",
                byKey(elements, "method:m()").getCodeMetadata().text());
    }

    @Test
    void emptyFileHasOnlyTheArtifactElement() {
        var elements = run("Empty.java", "", 512);
        assertEquals(1, elements.size());
        assertNull(elements.get(0).getCodeMetadata());
    }

    @Test
    void unsupportedLanguageIsReportedExplicitly() {
        String python = "def f():\n    return 1\n";
        var elements = run("tool.py", python, 512);
        assertEquals(2, elements.size());
        var metadata = elements.get(1).getCodeMetadata();
        assertEquals(Status.UNSUPPORTED, metadata.status());
        assertEquals(Role.EXCLUDED, metadata.role());
        assertEquals("UNSUPPORTED_LANGUAGE", metadata.diagnostics().get(0).code());
        assertFalse(elements.get(1).isCompare());
        assertInvariants(python, elements);
    }

    @Test
    void syntaxErrorsExcludeOnlyAmbiguousDeclarations() {
        String code = "class A {\n  void ok() {}\n  void broken( {\n    int = ;\n  }\n  void alsoOk() {}\n}\n";
        var elements = run("E.java", code, 512);
        assertInvariants(code, elements);
        var excluded = elements.stream()
                .map(Element::getCodeMetadata)
                .filter(m -> m != null && m.status() == Status.ERROR)
                .toList();
        assertFalse(excluded.isEmpty());
        assertTrue(excluded.stream()
                .allMatch(m -> m.role() == Role.EXCLUDED && !m.diagnostics().isEmpty()));
        assertEquals(
                Status.PARTIAL, byKey(elements, "#class:A").getCodeMetadata().status());
        assertEquals(
                Role.COMPARABLE,
                byKey(elements, "method:ok()").getCodeMetadata().role());
    }

    @Test
    void oversizedMethodsAreSplitAtStatementBoundaries() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            body.append("    int v").append(i).append(" = compute(").append(i).append(");\n");
        }
        String code = "class A {\n  int big() {\n" + body + "    return v0;\n  }\n}\n";
        var elements = run("B.java", code, 40);
        assertInvariants(code, elements);
        var method = byKey(elements, "#class:A/method:big()");
        assertEquals(Role.CONTAINER, method.getCodeMetadata().role());
        assertEquals(
                "SPLIT_OVER_BUDGET",
                method.getCodeMetadata().diagnostics().get(0).code());
        var fragments = elements.stream().filter(e -> e.getParent() == method).toList();
        assertTrue(fragments.size() > 1);
        for (Element fragment : fragments) {
            var metadata = fragment.getCodeMetadata();
            assertEquals("fragment", metadata.kind());
            assertEquals(Status.FRAGMENT, metadata.status());
            assertEquals(method.getCodeMetadata().logicalKey(), metadata.originLogicalKey());
            assertTrue(CodeStructuralPreprocessor.estimateTokens(metadata.text()) <= 40);
        }
        // Statements are never cut: every statement text appears whole in exactly one fragment.
        for (int i = 0; i < 12; i++) {
            String statement = "int v" + i + " = compute(" + i + ");";
            assertEquals(
                    1,
                    fragments.stream()
                            .filter(f -> f.getCodeMetadata().text().contains(statement))
                            .count());
        }
    }

    @Test
    void indivisibleOversizedNodesAreExcludedWithoutTruncation() {
        String code = "class A {\n  String m() { return \"" + "x".repeat(400) + "\"; }\n}\n";
        var elements = run("S.java", code, 20);
        assertInvariants(code, elements);
        // The method can only be split down to the string literal, which is indivisible.
        var oversized = elements.stream()
                .map(Element::getCodeMetadata)
                .filter(m -> m != null && m.status() == Status.OVERSIZED)
                .toList();
        assertEquals(1, oversized.size());
        assertEquals(Role.EXCLUDED, oversized.get(0).role());
        assertEquals(
                "OVERSIZED_INDIVISIBLE", oversized.get(0).diagnostics().get(0).code());
        assertTrue(oversized.get(0).text().contains("x".repeat(400)));
    }

    @Test
    void localAndAnonymousClassesAndLambdasStayInsideTheirUnit() {
        String code = "class A {\n  Runnable r = () -> {};\n  void m() {\n    class L { void inner() {} }\n"
                + "    new Object() { void anon() {} };\n  }\n}\n";
        var elements = run("L.java", code, 512);
        assertInvariants(code, elements);
        assertEquals(
                List.of("#class:A", "#class:A/field:r", "#class:A/method:m()"),
                keys(elements).stream().map(k -> k.substring(k.indexOf('#'))).toList());
        assertTrue(byKey(elements, "method:m()").getCodeMetadata().text().contains("void inner()"));
    }

    @Test
    void extractionIsDeterministicAndThreadSafe() throws Exception {
        List<String> expected = keys(run("src/demo/A.java", SIMPLE, 512));
        var failures = new ArrayList<Throwable>();
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    for (int j = 0; j < 20; j++) {
                        assertEquals(expected, keys(run("src/demo/A.java", SIMPLE, 512)));
                    }
                } catch (Throwable t) {
                    synchronized (failures) {
                        failures.add(t);
                    }
                }
            }));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertTrue(failures.isEmpty(), failures.toString());
    }

    @Test
    void metadataIsSerializable() throws Exception {
        var elements = run("src/demo/A.java", SIMPLE, 512);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (Element element : elements) {
            var restored = mapper.readValue(mapper.writeValueAsString(element), Element.class);
            assertEquals(element.getCodeMetadata(), restored.getCodeMetadata());
        }
        assertNotNull(CodeMetadata.Status.valueOf("COMPLETE"));
    }

    @Test
    void moveKeepsEmbeddingInputButNotRangesAndEditChangesIt() {
        String original = "class A {\n  int m() { return 1; }\n}\n";
        String moved = "\n\n// moved\n" + original;
        String edited = original.replace("return 1", "return 2");
        var before = byKey(run("A.java", original, 512), "method:m()");
        var after = byKey(run("A.java", moved, 512), "method:m()");
        var changed = byKey(run("A.java", edited, 512), "method:m()");
        // The cache key is the element content: it must not depend on lines.
        assertEquals(before.getContent(), after.getContent());
        assertNotEquals(
                before.getCodeMetadata().location(), after.getCodeMetadata().location());
        assertNotEquals(before.getContent(), changed.getContent());
    }

    @Test
    void onlyCallablesAreComparableAndContextIsRetained() {
        String code = """
                class A {
                  int x;
                  static { System.out.println("init"); }
                  { x = 1; }
                  A(int x) { this.x = x; }
                  int getX() { return x; }
                  void setX(int x) { this.x = x; }
                  @Override public int hashCode() { return x; }
                  interface I { int LIMIT = 1; void run(); }
                  enum E { ONE }
                  @interface Tag { String value(); }
                  class Empty {}
                  record R(int x) { R {} }
                }
                """;
        var elements = run("A.java", code, 512);
        assertInvariants(code, elements);
        assertEquals(6, elements.stream().filter(Element::isCompare).count());
        for (var e : elements) {
            var m = e.getCodeMetadata();
            if (m == null || m.role() == Role.CONTAINER) continue;
            boolean callable = m.kind().equals("method") || m.kind().equals("constructor");
            assertEquals(callable, e.isCompare(), m.logicalKey());
            if (!callable) {
                assertEquals(Role.EXCLUDED, m.role());
                assertEquals(Status.COMPLETE, m.status());
                assertEquals("NOT_CALLABLE", m.diagnostics().getFirst().code());
            }
        }
    }

    @Test
    void retrievalNeverOffersContextEvenWithIdenticalEmbeddings() {
        var elements = run("A.java", SIMPLE, 512);
        var vectors = elements.stream()
                .map(e -> new edu.kit.kastel.sdq.lissa.ratlr.utils.Pair<>(e, new float[] {1}))
                .toList();
        var store = new edu.kit.kastel.sdq.lissa.ratlr.elementstore.TargetElementStore(
                vectors, (query, candidates) -> candidates.stream()
                        .map(p -> new edu.kit.kastel.sdq.lissa.ratlr.utils.Pair<>(p.first(), 1f))
                        .toList());
        assertEquals(elements.size(), store.getAllElements().size());
        var retrieved = store.findSimilar(vectors.getFirst());
        assertEquals(elements.stream().filter(Element::isCompare).toList(), retrieved);
        assertTrue(retrieved.stream().allMatch(e -> List.of("method", "constructor")
                .contains(e.getCodeMetadata().kind())));
    }

    @Test
    void largeContextIsNotSplitIntoComparableFragments() {
        String code = "class A { String s = \"" + "x".repeat(400) + "\"; static { "
                + "System.out.println(1);".repeat(30) + " } }";
        var elements = run("A.java", code, 20);
        assertInvariants(code, elements);
        assertEquals(0, elements.stream().filter(Element::isCompare).count());
        assertEquals(4, elements.size()); // file, class, field, initializer
        for (String key : List.of("field:s", "initializer:static")) {
            var m = byKey(elements, key).getCodeMetadata();
            assertEquals("NOT_CALLABLE", m.diagnostics().getFirst().code());
            assertEquals(Status.COMPLETE, m.status());
        }
    }

    @Test
    void oversizedConstructorKeepsOnlyItsFragmentsComparable() {
        String code = "class A { A() { " + "work();".repeat(40) + " } }";
        var elements = run("A.java", code, 20);
        assertInvariants(code, elements);
        var constructor = byKey(elements, "constructor:A()");
        assertFalse(constructor.isCompare());
        assertEquals(Role.CONTAINER, constructor.getCodeMetadata().role());
        assertTrue(elements.stream().anyMatch(Element::isCompare));
        for (var e : elements.stream().filter(Element::isCompare).toList()) {
            assertEquals("fragment", e.getCodeMetadata().kind());
            assertEquals(
                    constructor.getCodeMetadata().logicalKey(),
                    e.getCodeMetadata().originLogicalKey());
        }
    }

    @Test
    void declaredParserVersionsMatchPom() throws Exception {
        String pom = java.nio.file.Files.readString(java.nio.file.Path.of("pom.xml"));
        assertTrue(pom.contains("<artifactId>tree-sitter</artifactId>\n      <version>"
                + CodeStructuralPreprocessor.PARSER_VERSION + "</version>"));
        assertTrue(pom.contains("<artifactId>tree-sitter-java</artifactId>\n      <version>"
                + CodeStructuralPreprocessor.GRAMMAR_VERSION + "</version>"));
        assertTrue(CodeStructuralPreprocessor.describe().contains("code_structural/"));
    }
}
