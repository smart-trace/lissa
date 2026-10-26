/* Licensed under MIT 2026. */
package edu.kit.kastel.sdq.lissa.ratlr.preprocessor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.treesitter.TSNode;
import org.treesitter.TSParser;
import org.treesitter.TSTree;
import org.treesitter.TreeSitterJava;

import edu.kit.kastel.sdq.lissa.ratlr.configuration.ModuleConfiguration;
import edu.kit.kastel.sdq.lissa.ratlr.context.ContextStore;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.Artifact;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Diagnostic;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Position;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Range;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Role;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.CodeMetadata.Status;
import edu.kit.kastel.sdq.lissa.ratlr.knowledge.Element;

/**
 * Segments Java source into syntactic units using Tree-sitter, keeping the original text and exact
 * ranges of every unit. It is the only segmentation method SmartTrace supports for code.
 *
 * <p>Policy summary (see core/docs/7_code_structural.md):
 * <ul>
 *   <li>Only methods and constructors are eligible comparable units; other declarations remain excluded context.
 *   <li>Types are containers, unless they have no members: then they remain excluded context.
 *   <li>Units above {@code max_tokens} become containers of fragments cut at tree boundaries. An
 *       indivisible node above the budget is excluded with a diagnostic; text is never truncated.
 *   <li>Declarations with syntax errors are excluded with a diagnostic; valid siblings are still extracted.
 *   <li>Local/anonymous classes and lambdas stay inside their enclosing unit.
 *   <li>Files that are not Java produce one excluded unit with an {@code UNSUPPORTED_LANGUAGE} diagnostic.
 * </ul>
 *
 * <p>Each call creates its own parser and tree, so instances can be shared between concurrent analyses.
 */
public class CodeStructuralPreprocessor extends Preprocessor {
    /** Version of the extraction rules; part of the analysis provenance. */
    public static final String VERSION = "2";

    /** Must match the dependency versions in pom.xml (checked by a test). */
    public static final String PARSER_VERSION = "0.26.6";

    public static final String GRAMMAR_VERSION = "0.23.5";

    private static final String TOKEN_ESTIMATOR = "ceil(codePoints/4)";
    private static final Set<String> COMMENTS = Set.of("line_comment", "block_comment");
    private static final Set<String> TYPES = Set.of(
            "class_declaration",
            "interface_declaration",
            "enum_declaration",
            "record_declaration",
            "annotation_type_declaration");
    private static final int MAX_ERROR_DIAGNOSTICS = 5;

    private final int maxTokens;

    public CodeStructuralPreprocessor(ModuleConfiguration configuration, ContextStore contextStore) {
        super(contextStore);
        this.maxTokens = configuration.argumentAsInt("max_tokens", 512);
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("max_tokens must be positive");
        }
    }

    /** Parser/grammar and rule versions for provenance. */
    public static String describe() {
        return "code_structural/" + VERSION + " tree-sitter=" + PARSER_VERSION + " tree-sitter-java=" + GRAMMAR_VERSION
                + " token-estimator=" + TOKEN_ESTIMATOR;
    }

    @Override
    public List<Element> preprocess(List<Artifact> artifacts) {
        List<Element> elements = new ArrayList<>();
        for (Artifact artifact : artifacts) {
            elements.addAll(preprocess(artifact));
        }
        return elements;
    }

    protected List<Element> preprocess(Artifact artifact) {
        Element root = new Element(artifact.getIdentifier(), artifact.getType(), artifact.getContent(), 0, null, false);
        List<Element> out = new ArrayList<>();
        out.add(root);
        var file = new FileContext(artifact.getIdentifier(), artifact.getOriginalContent(), root, out);
        if (!file.path.toLowerCase().endsWith(".java")) {
            file.unsupported();
            return out;
        }
        try (TSParser parser = new TSParser()) {
            if (!parser.setLanguage(new TreeSitterJava())) {
                throw new IllegalStateException("Tree-sitter Java grammar is incompatible with the parser binding");
            }
            try (TSTree tree = parser.parseString(null, file.text)) {
                if (tree == null) {
                    throw new IllegalStateException("Tree-sitter could not parse " + file.path);
                }
                file.visitProgram(tree.getRootNode());
            }
        }
        return out;
    }

    static int estimateTokens(String text) {
        return (text.codePointCount(0, text.length()) + 3) / 4;
    }

    private static boolean absent(TSNode node) {
        return node == null || node.isNull();
    }

    private static TSNode field(TSNode node, String name) {
        TSNode child = node.getChildByFieldName(name);
        return absent(child) ? null : child;
    }

    private static List<TSNode> named(TSNode node) {
        List<TSNode> children = new ArrayList<>();
        for (int i = 0; i < node.getNamedChildCount(); i++) {
            children.add(node.getNamedChild(i));
        }
        return children;
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder();
        for (char c : value.toCharArray()) {
            if (c == '/' || c == '#' || c == '~' || c == '%' || c == '$') {
                out.append('%').append(String.format("%02X", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String sha8(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                out.append(String.format("%02x", digest[i]));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Where a unit lives: its container element and symbolic names. */
    private record Scope(Element parent, String keyPath, String qualifiedName, int depth) {}

    private final class FileContext {
        final String path;
        final String text;
        final Element fileElement;
        final List<Element> out;
        final int[] byteToChar;
        final int[] lineStarts;
        final Map<String, Integer> keyCounts = new HashMap<>();
        String packageName = "";

        FileContext(String path, String text, Element fileElement, List<Element> out) {
            this.path = path;
            this.text = text;
            this.fileElement = fileElement;
            this.out = out;
            this.byteToChar = byteToChar(text);
            this.lineStarts = lineStarts(text);
        }

        private static int[] byteToChar(String text) {
            int[] map = new int[text.getBytes(StandardCharsets.UTF_8).length + 1];
            int bytes = 0;
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                int chars = Character.charCount(cp);
                int size = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
                for (int b = 0; b < size; b++) {
                    map[bytes + b] = i;
                }
                bytes += size;
                i += chars;
            }
            map[bytes] = text.length();
            return map;
        }

        private static int[] lineStarts(String text) {
            List<Integer> starts = new ArrayList<>(List.of(0));
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\n' || (c == '\r' && (i + 1 >= text.length() || text.charAt(i + 1) != '\n'))) {
                    starts.add(i + 1);
                }
            }
            return starts.stream().mapToInt(Integer::intValue).toArray();
        }

        int chr(int byteOffset) {
            return byteToChar[byteOffset];
        }

        Position position(int charOffset) {
            int index = Arrays.binarySearch(lineStarts, charOffset);
            int line = index >= 0 ? index : -index - 2;
            return new Position(line, charOffset - lineStarts[line]);
        }

        Range range(int start, int end) {
            return new Range(position(start), position(end));
        }

        Range range(TSNode node) {
            return range(chr(node.getStartByte()), chr(node.getEndByte()));
        }

        String slice(TSNode node) {
            return text.substring(chr(node.getStartByte()), chr(node.getEndByte()));
        }

        /** Start of the node, extended to adjacent leading comments that do not trail the previous member. */
        int startWithDocs(TSNode node) {
            int start = chr(node.getStartByte());
            TSNode current = node;
            while (true) {
                TSNode previous = current.getPrevSibling();
                if (absent(previous) || !COMMENTS.contains(previous.getType())) {
                    return start;
                }
                String gap = text.substring(chr(previous.getEndByte()), start);
                if (!gap.isBlank()
                        || gap.replace("\r\n", "\n").replaceAll("[^\r\n]", "").length() > 1) {
                    return start;
                }
                TSNode before = previous.getPrevSibling();
                if (!absent(before)
                        && before.getEndPoint().getRow()
                                == previous.getStartPoint().getRow()) {
                    return start;
                }
                start = chr(previous.getStartByte());
                current = previous;
            }
        }

        void collectErrors(TSNode node, List<Diagnostic> found) {
            if (found.size() >= MAX_ERROR_DIAGNOSTICS) {
                return;
            }
            if (node.isError() || node.isMissing()) {
                found.add(new Diagnostic(
                        node.isMissing() ? "PARSE_MISSING_NODE" : "PARSE_ERROR",
                        "Syntax error region; declaration is ambiguous",
                        range(node)));
            } else if (node.hasError()) {
                for (int i = 0; i < node.getChildCount(); i++) {
                    collectErrors(node.getChild(i), found);
                }
            }
        }

        String uniqueKey(String keyPath) {
            int count = keyCounts.merge(keyPath, 1, Integer::sum);
            return count == 1 ? keyPath : keyPath + "~" + count;
        }

        Element emit(
                Scope scope,
                String kind,
                String name,
                String segment,
                int start,
                int end,
                TSNode nameNode,
                Role role,
                Status status,
                List<Diagnostic> diagnostics,
                String origin) {
            String keyPath = uniqueKey(scope.keyPath().isEmpty() ? segment : scope.keyPath() + "/" + segment);
            String unitText = text.substring(start, end);
            Range location = range(start, end);
            Range selection = nameNode == null ? null : range(nameNode);
            String qualified = name == null ? scope.qualifiedName() : join(scope.qualifiedName(), name);
            var metadata = new CodeMetadata(
                    path,
                    unitText,
                    "java",
                    kind,
                    name,
                    qualified,
                    path + "#" + keyPath,
                    location,
                    selection,
                    role,
                    status,
                    origin,
                    diagnostics);
            String content = role == Role.COMPARABLE
                    ? "// File: " + path + "\n// Unit: " + kind + " " + qualified
                            + (origin == null ? "" : "\n// Fragment of: " + scope.qualifiedName()) + "\n" + unitText
                    : unitText;
            var element = new Element(
                    path + SEPARATOR + keyPath,
                    "source code " + kind,
                    content,
                    scope.depth() + 1,
                    scope.parent(),
                    role == Role.COMPARABLE,
                    metadata);
            out.add(element);
            return element;
        }

        private String join(String prefix, String name) {
            return prefix.isEmpty() ? name : prefix + "." + name;
        }

        void unsupported() {
            String extension = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : "unknown";
            var scope = new Scope(fileElement, "", "", 0);
            emit(
                    scope,
                    "file",
                    null,
                    "file",
                    0,
                    text.length(),
                    null,
                    Role.EXCLUDED,
                    Status.UNSUPPORTED,
                    List.of(new Diagnostic(
                            "UNSUPPORTED_LANGUAGE",
                            "code_structural only supports Java; '." + extension + "' files are not segmented",
                            range(0, text.length()))),
                    null);
        }

        void visitProgram(TSNode program) {
            var scope = new Scope(fileElement, "", "", 0);
            List<TSNode> header = new ArrayList<>();
            for (TSNode child : named(program)) {
                String type = child.getType();
                if (type.equals("package_declaration")) {
                    header.add(child);
                    for (TSNode part : named(child)) {
                        if (!COMMENTS.contains(part.getType())) {
                            packageName = slice(part);
                        }
                    }
                } else if (type.equals("import_declaration")) {
                    header.add(child);
                }
            }
            if (!header.isEmpty()) {
                int start = chr(header.get(0).getStartByte());
                int end = chr(header.get(header.size() - 1).getEndByte());
                emit(
                        scope,
                        "header",
                        null,
                        "header",
                        start,
                        end,
                        null,
                        Role.EXCLUDED,
                        Status.COMPLETE,
                        List.of(new Diagnostic(
                                "NOT_COMPARABLE", "Package and imports are not comparable units", range(start, end))),
                        null);
            }
            var top = new Scope(fileElement, "", packageName, 0);
            for (TSNode child : named(program)) {
                String type = child.getType();
                if (type.equals("package_declaration")
                        || type.equals("import_declaration")
                        || COMMENTS.contains(type)) {
                    continue;
                }
                visitMember(child, top);
            }
        }

        void visitMember(TSNode node, Scope scope) {
            String type = node.getType();
            if (COMMENTS.contains(type)) {
                return;
            }
            if (node.isError()) {
                errorRegion(node, scope);
            } else if (TYPES.contains(type)) {
                visitType(node, scope);
            } else {
                switch (type) {
                    case "method_declaration" -> callable(node, scope, "method", signature(node, field(node, "name")));
                    case "constructor_declaration" ->
                        callable(node, scope, "constructor", signature(node, field(node, "name")));
                    case "compact_constructor_declaration" -> callable(node, scope, "constructor", "(compact)");
                    case "field_declaration" -> variables(node, scope, "field");
                    case "constant_declaration" -> variables(node, scope, "constant");
                    case "static_initializer" -> unit(node, scope, "initializer", null, "initializer:static", null);
                    case "block" -> unit(node, scope, "initializer", null, "initializer:instance", null);
                    case "enum_constant" -> {
                        TSNode name = field(node, "name");
                        unit(node, scope, "enum_constant", slice(name), "enum_constant:" + escape(slice(name)), name);
                    }
                    case "annotation_type_element_declaration" -> {
                        TSNode name = field(node, "name");
                        unit(
                                node,
                                scope,
                                "annotation_element",
                                slice(name),
                                "annotation_element:" + escape(slice(name)),
                                name);
                    }
                    default -> unknown(node, scope);
                }
            }
        }

        private String signature(TSNode node, TSNode name) {
            TSNode parameters = field(node, "parameters");
            List<String> types = new ArrayList<>();
            if (parameters != null) {
                for (TSNode parameter : named(parameters)) {
                    if (parameter.getType().equals("formal_parameter")) {
                        TSNode type = field(parameter, "type");
                        types.add(type == null ? "?" : slice(type).replaceAll("\\s+", ""));
                    } else if (parameter.getType().equals("spread_parameter")) {
                        TSNode type = named(parameter).isEmpty()
                                ? null
                                : named(parameter).get(0);
                        types.add((type == null ? "?" : slice(type).replaceAll("\\s+", "")) + "...");
                    }
                }
            }
            return "(" + String.join(",", types) + ")";
        }

        void callable(TSNode node, Scope scope, String kind, String signature) {
            TSNode name = field(node, "name");
            String simple = slice(name);
            unit(node, scope, kind, simple, kind + ":" + escape(simple) + escape(signature), name);
        }

        void variables(TSNode node, Scope scope, String kind) {
            List<String> names = new ArrayList<>();
            TSNode first = null;
            for (TSNode child : named(node)) {
                if (child.getType().equals("variable_declarator")) {
                    TSNode name = field(child, "name");
                    if (name != null) {
                        names.add(slice(name));
                        if (first == null) {
                            first = name;
                        }
                    }
                }
            }
            String joined = String.join(",", names);
            unit(node, scope, kind, joined, kind + ":" + escape(joined), first);
        }

        void visitType(TSNode node, Scope scope) {
            TSNode name = field(node, "name");
            String kind =
                    switch (node.getType()) {
                        case "class_declaration" -> "class";
                        case "interface_declaration" -> "interface";
                        case "enum_declaration" -> "enum";
                        case "record_declaration" -> "record";
                        default -> "annotation";
                    };
            String simple = slice(name);
            TSNode body = field(node, "body");
            List<TSNode> members = new ArrayList<>();
            if (body != null) {
                for (TSNode member : named(body)) {
                    if (member.getType().equals("enum_body_declarations")) {
                        members.addAll(named(member));
                    } else {
                        members.add(member);
                    }
                }
            }
            boolean hasMembers = members.stream().anyMatch(m -> !COMMENTS.contains(m.getType()));
            String segment = kind + ":" + escape(simple);
            if (!hasMembers) {
                unit(node, scope, kind, simple, segment, name);
                return;
            }
            List<Diagnostic> diagnostics = new ArrayList<>();
            collectErrors(node, diagnostics);
            Element container = emit(
                    scope,
                    kind,
                    simple,
                    segment,
                    startWithDocs(node),
                    chr(node.getEndByte()),
                    name,
                    Role.CONTAINER,
                    diagnostics.isEmpty() ? Status.COMPLETE : Status.PARTIAL,
                    diagnostics,
                    null);
            var metadata = container.getCodeMetadata();
            var inner = new Scope(
                    container,
                    metadata.logicalKey().substring(path.length() + 1),
                    metadata.qualifiedName(),
                    scope.depth() + 1);
            for (TSNode member : members) {
                visitMember(member, inner);
            }
        }

        /** Emits one comparable unit, splits it when above budget, or excludes it with a diagnostic. */
        void unit(TSNode node, Scope scope, String kind, String name, String segment, TSNode nameNode) {
            int start = startWithDocs(node);
            int end = chr(node.getEndByte());
            List<Diagnostic> errors = new ArrayList<>();
            collectErrors(node, errors);
            if (!errors.isEmpty()) {
                emit(scope, kind, name, segment, start, end, nameNode, Role.EXCLUDED, Status.ERROR, errors, null);
                return;
            }
            // Apply eligibility before splitting: context must never produce comparable fragments.
            if (!kind.equals("method") && !kind.equals("constructor")) {
                emit(
                        scope,
                        kind,
                        name,
                        segment,
                        start,
                        end,
                        nameNode,
                        Role.EXCLUDED,
                        Status.COMPLETE,
                        List.of(new Diagnostic(
                                "NOT_CALLABLE",
                                "Only methods and constructors are comparable; declaration retained as context",
                                range(start, end))),
                        null);
                return;
            }
            if (estimateTokens(text.substring(start, end)) <= maxTokens) {
                emit(
                        scope,
                        kind,
                        name,
                        segment,
                        start,
                        end,
                        nameNode,
                        Role.COMPARABLE,
                        Status.COMPLETE,
                        List.of(),
                        null);
                return;
            }
            TSNode splitRoot = splitRoot(node);
            if (named(splitRoot).isEmpty()) {
                emit(
                        scope,
                        kind,
                        name,
                        segment,
                        start,
                        end,
                        nameNode,
                        Role.EXCLUDED,
                        Status.OVERSIZED,
                        List.of(oversized(range(start, end))),
                        null);
                return;
            }
            Element container = emit(
                    scope,
                    kind,
                    name,
                    segment,
                    start,
                    end,
                    nameNode,
                    Role.CONTAINER,
                    Status.COMPLETE,
                    List.of(new Diagnostic(
                            "SPLIT_OVER_BUDGET",
                            "Unit exceeds " + maxTokens + " estimated tokens and was split into fragments",
                            range(start, end))),
                    null);
            var metadata = container.getCodeMetadata();
            var inner = new Scope(
                    container,
                    metadata.logicalKey().substring(path.length() + 1),
                    metadata.qualifiedName(),
                    scope.depth() + 1);
            splitInto(splitRoot, inner, metadata.logicalKey());
        }

        private Diagnostic oversized(Range range) {
            return new Diagnostic(
                    "OVERSIZED_INDIVISIBLE",
                    "Indivisible node exceeds " + maxTokens + " estimated tokens; excluded without truncation",
                    range);
        }

        private TSNode splitRoot(TSNode node) {
            TSNode body = field(node, "body");
            if (body != null && body.getType().equals("block")) {
                return body;
            }
            if (node.getType().equals("static_initializer")) {
                for (TSNode child : named(node)) {
                    if (child.getType().equals("block")) {
                        return child;
                    }
                }
            }
            return node;
        }

        /** Groups consecutive children (statements and comments) up to the budget; recurses into oversized ones. */
        private void splitInto(TSNode root, Scope scope, String origin) {
            int groupStart = -1;
            int groupEnd = -1;
            for (TSNode item : named(root)) {
                int itemStart = chr(item.getStartByte());
                int itemEnd = chr(item.getEndByte());
                if (estimateTokens(text.substring(itemStart, itemEnd)) > maxTokens) {
                    flush(scope, groupStart, groupEnd, origin);
                    groupStart = -1;
                    if (named(item).isEmpty()) {
                        emit(
                                scope,
                                "fragment",
                                null,
                                "fragment:" + sha8(text.substring(itemStart, itemEnd)),
                                itemStart,
                                itemEnd,
                                null,
                                Role.EXCLUDED,
                                Status.OVERSIZED,
                                List.of(oversized(range(itemStart, itemEnd))),
                                origin);
                    } else {
                        splitInto(item, scope, origin);
                    }
                    continue;
                }
                if (groupStart >= 0 && estimateTokens(text.substring(groupStart, itemEnd)) > maxTokens) {
                    flush(scope, groupStart, groupEnd, origin);
                    groupStart = -1;
                }
                if (groupStart < 0) {
                    groupStart = itemStart;
                }
                groupEnd = itemEnd;
            }
            flush(scope, groupStart, groupEnd, origin);
        }

        private void flush(Scope scope, int start, int end, String origin) {
            if (start >= 0) {
                emit(
                        scope,
                        "fragment",
                        null,
                        "fragment:" + sha8(text.substring(start, end)),
                        start,
                        end,
                        null,
                        Role.COMPARABLE,
                        Status.FRAGMENT,
                        List.of(),
                        origin);
            }
        }

        void errorRegion(TSNode node, Scope scope) {
            List<Diagnostic> errors = new ArrayList<>();
            collectErrors(node, errors);
            String regionText = slice(node);
            emit(
                    scope,
                    "error_region",
                    null,
                    "error_region:" + sha8(regionText),
                    chr(node.getStartByte()),
                    chr(node.getEndByte()),
                    null,
                    Role.EXCLUDED,
                    Status.ERROR,
                    errors,
                    null);
        }

        void unknown(TSNode node, Scope scope) {
            String regionText = slice(node);
            emit(
                    scope,
                    "unknown",
                    null,
                    "unknown:" + escape(node.getType()) + ":" + sha8(regionText),
                    chr(node.getStartByte()),
                    chr(node.getEndByte()),
                    null,
                    Role.EXCLUDED,
                    Status.PARTIAL,
                    List.of(new Diagnostic(
                            "UNSUPPORTED_NODE",
                            "Java node '" + node.getType() + "' has no extraction rule",
                            range(node))),
                    null);
        }
    }
}
