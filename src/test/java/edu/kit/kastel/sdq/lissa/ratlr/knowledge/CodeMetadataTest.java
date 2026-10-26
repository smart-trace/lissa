/* Licensed under MIT 2026. */
package edu.kit.kastel.sdq.lissa.ratlr.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class CodeMetadataTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void preservesOriginalTextAndStructuralMetadata() throws Exception {
        String text = "void m() {\r\n  // 😀\r\n}";
        var range = new CodeMetadata.Range(new CodeMetadata.Position(1, 0), new CodeMetadata.Position(3, 1));
        var selection = new CodeMetadata.Range(new CodeMetadata.Position(1, 5), new CodeMetadata.Position(1, 6));
        var metadata = new CodeMetadata(
                "src/A.java",
                text,
                "java",
                "method",
                "m",
                "A.m",
                "src/A.java#A/m()",
                range,
                selection,
                CodeMetadata.Role.COMPARABLE,
                CodeMetadata.Status.COMPLETE,
                null,
                List.of());
        var root = new Element("src/A.java", "source code", "class A {}", 0, null, false);
        var element = new Element("method-id", "method", "Context: A\n" + text, 2, root, true, metadata);
        var restored = mapper.readValue(mapper.writeValueAsString(element), Element.class);
        restored.init(Map.of(root.getIdentifier(), root));
        assertEquals(metadata, restored.getCodeMetadata());
        assertSame(root, restored.getParent());
        assertTrue(restored.isCompare());
        assertEquals(text, restored.getCodeMetadata().text());
        assertEquals("Context: A\n" + text, element.getOriginalContent());
        assertFalse(element.getContent().contains("\r"));
    }

    @Test
    void readsLegacyElementsWithoutInventingSourceFacts() throws Exception {
        var element = mapper.readValue("""
                {"type":"element","identifier":"old","content":"snippet",
                 "granularity":1,"parentId":null,"compare":true}
                """, Element.class);
        assertNull(element.getCodeMetadata());
        assertTrue(element.isCompare());
    }

    @Test
    void rejectsInvalidRangesAndSelection() {
        var start = new CodeMetadata.Position(0, 0);
        var end = new CodeMetadata.Position(0, 10);
        var range = new CodeMetadata.Range(start, end);
        assertThrows(IllegalArgumentException.class, () -> new CodeMetadata.Position(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> new CodeMetadata.Range(end, start));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CodeMetadata(
                        "A.java",
                        "",
                        "java",
                        "method",
                        "m",
                        "A.m",
                        "A/m()",
                        range,
                        new CodeMetadata.Range(start, new CodeMetadata.Position(1, 0)),
                        CodeMetadata.Role.COMPARABLE,
                        CodeMetadata.Status.COMPLETE,
                        null,
                        List.of()));
    }
}
