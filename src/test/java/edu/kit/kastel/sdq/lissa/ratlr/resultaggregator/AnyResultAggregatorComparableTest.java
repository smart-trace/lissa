/* Licensed under MIT 2026. */
package edu.kit.kastel.sdq.lissa.ratlr.resultaggregator;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import edu.kit.kastel.sdq.lissa.ratlr.classifier.ClassificationResult;
import edu.kit.kastel.sdq.lissa.ratlr.configuration.ModuleConfiguration;
import edu.kit.kastel.sdq.lissa.ratlr.context.ContextStore;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.Element;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.TraceLink;

class AnyResultAggregatorComparableTest {
    @Test
    void comparableTargetsKeepNestedUnitsInsteadOfCollapsingThemToAFixedDepth() {
        var file = new Element("A.java", "source code", "x", 0, null, false);
        var outer = new Element("A.java$class:A", "type", "x", 1, file, false);
        var inner = new Element("A.java$class:A/class:B", "type", "x", 2, outer, false);
        var method = new Element("A.java$class:A/class:B/method:m()", "method", "x", 3, inner, true);
        var sentence = new Element("sad", "sentence", "x", 1, null, true);
        var result = new ClassificationResult(sentence, method, 1.0);

        var comparable = new AnyResultAggregator(
                new ModuleConfiguration(
                        "any_connection", Map.of("source_granularity", "1", "target_granularity", "comparable")),
                new ContextStore());
        assertEquals(
                Set.of(new TraceLink("sad", method.getIdentifier())),
                comparable.aggregate(List.of(sentence), List.of(method), List.of(result)));

        // A fixed depth would have replaced the method by its depth-1 ancestor.
        var fixed = new AnyResultAggregator(
                new ModuleConfiguration("any_connection", Map.of("source_granularity", "1", "target_granularity", "1")),
                new ContextStore());
        assertEquals(
                Set.of(new TraceLink("sad", outer.getIdentifier())),
                fixed.aggregate(List.of(sentence), List.of(file, outer, inner, method), List.of(result)));
    }
}
