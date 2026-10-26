/* Licensed under MIT 2026. */
package edu.kit.kastel.sdq.lissa.ratlr.knowledge;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/** Structural source facts, independent of parser objects and enriched model input. */
public record CodeMetadata(
        String artifactPath,
        String text,
        String language,
        String kind,
        @Nullable String name,
        @Nullable String qualifiedName,
        String logicalKey,
        Range location,
        @Nullable Range selectionRange,
        Role role,
        Status status,
        @Nullable String originLogicalKey,
        List<Diagnostic> diagnostics) {
    public CodeMetadata {
        Objects.requireNonNull(artifactPath);
        Objects.requireNonNull(text);
        Objects.requireNonNull(language);
        Objects.requireNonNull(kind);
        Objects.requireNonNull(logicalKey);
        Objects.requireNonNull(location);
        Objects.requireNonNull(role);
        Objects.requireNonNull(status);
        diagnostics = List.copyOf(diagnostics);
        if (selectionRange != null && !location.contains(selectionRange)) {
            throw new IllegalArgumentException("Selection outside source range");
        }
    }

    public enum Role {
        CONTAINER,
        COMPARABLE,
        EXCLUDED
    }

    public enum Status {
        COMPLETE,
        FRAGMENT,
        PARTIAL,
        ERROR,
        UNSUPPORTED,
        OVERSIZED
    }

    /** Zero-based line and UTF-16 column. */
    public record Position(int line, int character) implements Comparable<Position> {
        public Position {
            if (line < 0 || character < 0) throw new IllegalArgumentException("Negative source position");
        }

        @Override
        public int compareTo(Position other) {
            int lines = Integer.compare(line, other.line);
            return lines != 0 ? lines : Integer.compare(character, other.character);
        }
    }

    /** Start inclusive, end exclusive. */
    public record Range(Position start, Position end) {
        public Range {
            Objects.requireNonNull(start);
            Objects.requireNonNull(end);
            if (start.compareTo(end) > 0) throw new IllegalArgumentException("Reversed source range");
        }

        public boolean contains(Range other) {
            return start.compareTo(other.start) <= 0 && end.compareTo(other.end) >= 0;
        }
    }

    public record Diagnostic(
            String code, String message, @Nullable Range location) {
        public Diagnostic {
            Objects.requireNonNull(code);
            Objects.requireNonNull(message);
        }
    }
}
