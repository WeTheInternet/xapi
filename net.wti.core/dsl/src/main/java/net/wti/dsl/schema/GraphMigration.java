package net.wti.dsl.schema;

import net.wti.dsl.graph.GraphValue;
import net.wti.dsl.schema.GraphManifest.Field;
import net.wti.dsl.schema.GraphManifest.Kind;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.annotation.ElementType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Migration of role-grouped decoded fields and ordered graph envelopes. */
public final class GraphMigration {
    private GraphMigration() {}

    /** Select only registered hooks whose declared pair matches the exact wire schemas. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface ForSchemas {
        String from();
        String to();
    }

    @FunctionalInterface
    public interface Hook<B> {
        void migrate(B current, Former former, Feedback feedback);
    }

    public static final class Former {
        public final String schemaId;
        public final Map<String, Object> fields;

        /** Populated by the wire decoder; fields remains the role-grouped hook API. */
        public final GraphValue graph;
        public final List<Retained> retained;

        public Former(String schemaId, Map<String, ?> fields) {
            this.schemaId = Objects.requireNonNull(schemaId);
            this.fields = copyObject(fields);
            this.graph = null;
            this.retained = Collections.emptyList();
        }

        private Map<String, Object> document() {
            return graph == null ? fields : nodeRecord(graph);
        }

        Former(String schemaId, GraphValue snapshot, List<Retained> retained) {
            this.schemaId = schemaId;
            this.graph = snapshot;
            this.fields = copyObject(grouped(snapshot));
            this.retained = Collections.unmodifiableList(new ArrayList<>(retained));
        }
    }

    public enum PointerSpace { FIELDS, GRAPH }

    /** One loss record, including its origin. Identical pointers can occur across or within hops. */
    public static final class Retained {
        public final String schemaId;
        public final PointerSpace space;
        public final String pointer;
        public final String reason;
        public final Object value;

        Retained(String schemaId, PointerSpace space, String pointer, String reason, Object value) {
            this.space = Objects.requireNonNull(space);
            this.schemaId = schemaId;
            this.pointer = Objects.requireNonNull(pointer);
            this.reason = Objects.requireNonNull(reason);
            this.value = copyValue(value);
        }
    }

    public static final class Feedback {
        private final Map<String, Object> extras = new LinkedHashMap<>();
        private final List<String> diagnostics = new ArrayList<>();
        private boolean failed;
        private final String schemaId;
        private final PointerSpace space;
        private final List<Retained> retained = new ArrayList<>();

        public Feedback() {
            schemaId = null;
            space = PointerSpace.FIELDS;
        }

        private Feedback(Former former) {
            schemaId = former.schemaId;
            space = former.graph == null ? PointerSpace.FIELDS : PointerSpace.GRAPH;
        }

        private void keep(String pointer, Object value, String reason) {
            retained.add(new Retained(schemaId, space, pointer, reason, value));
            extras.put(pointer, value);
            report(pointer, reason);
        }

        public void report(String pointer, String message) { diagnostics.add(pointer + ": " + message); }
        public void error(String pointer, String message) { failed = true; report(pointer, message); }
    }

    public static final class Result<T> {
        public final T current;
        public final String targetId;
        public final List<Retained> retained;
        public final Former former;
        /** Current-hop lookup. The retained list carries the full, collision-preserving history. */
        public final Map<String, Object> extras;
        public final List<String> diagnostics;

        private Result(T current, Former former, Feedback feedback, String targetId) {
            this.targetId = targetId;
            List<Retained> all = new ArrayList<>(former.retained);
            feedback.retained.sort(Comparator.comparing(loss -> loss.pointer));
            all.addAll(feedback.retained);
            this.retained = Collections.unmodifiableList(all);
            this.current = current;
            this.former = former;
            this.extras = Collections.unmodifiableMap(new LinkedHashMap<>(feedback.extras));
            this.diagnostics = Collections.unmodifiableList(new ArrayList<>(feedback.diagnostics));
        }
    }

    public static <B, T> Result<T> migrate(Former former, Collection<GraphManifest> known, GraphManifest target,
            Function<GraphValue.Builder, B> wrap, Function<B, T> freeze, Iterable<? extends Hook<B>> hooks) {
        Feedback feedback = new Feedback(former);
        GraphManifest source = null;
        for (GraphManifest candidate : known) if (candidate.id().equals(former.schemaId)) source = candidate;
        if (source == null) {
            feedback.keep("", former.document(), "Unknown source schema " + former.schemaId);
            return new Result<>(null, former, feedback, target.id());
        }
        String tag = target.root();
        GraphValue.Builder root = new GraphValue.Builder(tag, required(target, tag));
        B builder = wrap.apply(root);
        try {
            Hook<B> selected = select(hooks, former.schemaId, target.id());
            if (source.root().equals(tag)) {
                if (former.graph == null) migrateNode(former.fields, "", tag, source, target, root, feedback);
                else migrateOrdered(former.graph, "", source, target, root, feedback);
            } else {
                feedback.keep("", former.document(), "Root type changed");
                if (selected == null) return new Result<>(null, former, feedback, target.id());
            }
            if (selected != null) selected.migrate(builder, former, feedback);
            if (!feedback.failed) return new Result<>(freeze.apply(builder), former, feedback, target.id());
        } catch (RuntimeException e) {
            feedback.error("", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        feedback.keep("", former.fields, "Migration incomplete; full source retained");
        return new Result<>(null, former, feedback, target.id());
    }

    private static <B> Hook<B> select(Iterable<? extends Hook<B>> hooks, String from, String to) {
        Hook<B> match = null;
        for (Hook<B> hook : hooks) {
            ForSchemas pair = hook.getClass().getAnnotation(ForSchemas.class);
            if (pair == null) throw new IllegalArgumentException("Missing @ForSchemas on " + hook.getClass().getName());
            if (from.equals(pair.from()) && to.equals(pair.to())) {
                if (match != null) throw new IllegalArgumentException("Ambiguous migration hooks");
                match = hook;
            }
        }
        return match;
    }

    static String[] required(GraphManifest schema, String tag) {
        return schema.elements().get(tag).values().stream().filter(f -> f.required)
                .map(f -> f.name).toArray(String[]::new);
    }

    private static String pointer(String parent, String key) {
        return parent + "/" + key.replace("~", "~0").replace("/", "~1");
    }

    private static void migrateNode(Map<String, ?> raw, String path, String tag, GraphManifest source,
            GraphManifest target, GraphValue.Builder output, Feedback feedback) {
        Map<String, Field> oldFields = source.elements().get(tag);
        Map<String, Field> newFields = target.elements().get(tag);
        for (Map.Entry<String, ?> entry : raw.entrySet()) {
            String name = entry.getKey();
            String location = pointer(path, name);
            Object value = entry.getValue();
            Field before = oldFields.get(name);
            Field after = newFields.get(name);
            if (before == null || after == null) {
                feedback.keep(location, value, before == null ? "Undeclared source field" : "No exact target field; rename unresolved");
            } else if (before.kind == Kind.CHILD && after.kind == Kind.CHILD &&
                    before.target.equals(after.target) && value instanceof List<?>) {
                List<?> items = (List<?>) value;
                if (items.isEmpty()) feedback.keep(location, items, "Preserved explicitly present empty role");
                for (int i = 0; i < items.size(); i++) {
                    Object item = items.get(i);
                    String itemPath = location + "/" + i;
                    if (item instanceof Map<?, ?>) {
                        GraphValue.Builder child = output.add(name, after.target, required(target, after.target));
                        migrateNode(asObject(item), itemPath, after.target, source, target, child, feedback);
                    } else feedback.keep(itemPath, item, "Expected a child object");
                }
            } else {
                migrateScalar(before, after, value, location, output, feedback);
            }
        }
    }

    private static void migrateScalar(Field before, Field after, Object value, String location,
            GraphValue.Builder output, Feedback feedback) {
        Object result = convert(before.kind, after.kind, value);
        if (result == null) feedback.keep(location, value, "Cannot convert " + before.kind.wire + " to " + after.kind.wire);
        else {
            output.set(after.name, result);
            if (before.kind == Kind.STRING && after.kind == Kind.INTEGER && !result.toString().equals(value)) {
                feedback.keep(location, value, "Converted integer; preserved original spelling");
            }
        }
    }

    private static Map<String, Object> grouped(GraphValue node) {
        Map<String, Object> fields = new LinkedHashMap<>(node.attributes());
        Map<String, List<Object>> roles = new LinkedHashMap<>();
        for (GraphValue.Edge edge : node.children()) {
            roles.computeIfAbsent(edge.role, ignored -> new ArrayList<>()).add(grouped(edge.value));
        }
        fields.putAll(roles);
        return fields;
    }

    private static Map<String, Object> edgeRecord(GraphValue.Edge edge) {
        Map<String, Object> record = nodeRecord(edge.value);
        record.put("role", edge.role);
        return record;
    }

    private static Map<String, Object> nodeRecord(GraphValue node) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("tag", node.tag());
        record.put("attributes", node.attributes());
        List<Object> children = new ArrayList<>();
        for (GraphValue.Edge child : node.children()) children.add(edgeRecord(child));
        record.put("edges", children);
        return record;
    }

    private static void migrateOrdered(GraphValue node, String path, GraphManifest source, GraphManifest target,
            GraphValue.Builder output, Feedback feedback) {
        Map<String, Field> before = source.elements().get(node.tag());
        Map<String, Field> after = target.elements().get(node.tag());
        for (Map.Entry<String, Object> attr : node.attributes().entrySet()) {
            String location = pointer(path + "/attributes", attr.getKey());
            Field field = after.get(attr.getKey());
            if (field == null) feedback.keep(location, attr.getValue(), "No exact target field; rename unresolved");
            else migrateScalar(before.get(attr.getKey()), field, attr.getValue(), location, output, feedback);
        }
        int index = 0;
        for (GraphValue.Edge edge : node.children()) {
            String location = path + "/edges/" + index++;
            Field field = after.get(edge.role);
            if (field == null || field.kind != Kind.CHILD || !edge.value.tag().equals(field.target)) {
                feedback.keep(location, edgeRecord(edge), "No compatible target child role");
            } else {
                GraphValue.Builder child = output.add(edge.role, field.target, required(target, field.target));
                migrateOrdered(edge.value, location, source, target, child, feedback);
            }
        }
    }

    private static Object convert(Kind before, Kind after, Object value) {
        if (before == Kind.STRING && value instanceof String) {
            if (after == Kind.STRING) return value;
            if (after == Kind.INTEGER && ((String) value).matches("[+-]?[0-9]+")) {
                try { return Integer.valueOf((String) value); }
                catch (NumberFormatException outOfRange) { return null; }
            }
        }
        if (before == Kind.INTEGER && (value instanceof Byte || value instanceof Short ||
                value instanceof Integer || value instanceof Long || value instanceof BigInteger)) {
            try {
                int exact = new BigInteger(value.toString()).intValueExact();
                if (after == Kind.STRING) return Integer.toString(exact);
                if (after == Kind.INTEGER) return exact;
            } catch (ArithmeticException outOfRange) { return null; }
        }
        if (before == Kind.BOOLEAN && after == Kind.BOOLEAN && value instanceof Boolean) return value;
        return null;
    }

    private static Map<String, Object> copyObject(Map<?, ?> raw) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (!(e.getKey() instanceof String)) throw new IllegalArgumentException("Expected a string wire key");
            copy.put((String) e.getKey(), copyValue(e.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object copyValue(Object raw) {
        if (raw instanceof Map<?, ?>) return copyObject((Map<?, ?>) raw);
        if (raw instanceof List<?>) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) raw) copy.add(copyValue(item));
            return Collections.unmodifiableList(copy);
        }
        if (raw == null || raw instanceof String || raw instanceof Boolean ||
                raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long ||
                raw instanceof Double || raw instanceof Float || raw.getClass() == BigInteger.class ||
                raw.getClass() == BigDecimal.class) return raw;
        throw new IllegalArgumentException("Unsupported decoded wire value " + raw.getClass().getName());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object copied) {
        // Former recursively checked all keys and made independent, unmodifiable collections.
        return (Map<String, Object>) copied;
    }
}
