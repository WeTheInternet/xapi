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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Migration of a decoded JSON object whose child roles contain ordered arrays of objects. */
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

        public Former(String schemaId, Map<String, ?> fields) {
            this.schemaId = Objects.requireNonNull(schemaId);
            this.fields = copyObject(fields);
        }
    }

    public static final class Feedback {
        private final Map<String, Object> extras = new LinkedHashMap<>();
        private final List<String> diagnostics = new ArrayList<>();
        private boolean failed;

        private void keep(String pointer, Object value, String reason) {
            extras.put(pointer, value);
            report(pointer, reason);
        }

        public void report(String pointer, String message) { diagnostics.add(pointer + ": " + message); }
        public void error(String pointer, String message) { failed = true; report(pointer, message); }
    }

    public static final class Result<T> {
        public final T current;
        public final Former former;
        /** Keys are JSON Pointers into the former document. The empty pointer denotes the entire document. */
        public final Map<String, Object> extras;
        public final List<String> diagnostics;

        private Result(T current, Former former, Feedback feedback) {
            this.current = current;
            this.former = former;
            this.extras = Collections.unmodifiableMap(new LinkedHashMap<>(feedback.extras));
            this.diagnostics = Collections.unmodifiableList(new ArrayList<>(feedback.diagnostics));
        }
    }

    public static <B, T> Result<T> migrate(Former former, Collection<GraphManifest> known, GraphManifest target,
            Function<GraphValue.Builder, B> wrap, Function<B, T> freeze, Iterable<? extends Hook<B>> hooks) {
        Feedback feedback = new Feedback();
        GraphManifest source = null;
        for (GraphManifest candidate : known) if (candidate.id().equals(former.schemaId)) source = candidate;
        if (source == null) {
            feedback.keep("", former.fields, "Unknown source schema " + former.schemaId);
            return new Result<>(null, former, feedback);
        }
        String tag = target.root();
        GraphValue.Builder root = new GraphValue.Builder(tag, required(target, tag));
        B builder = wrap.apply(root);
        try {
            Hook<B> selected = select(hooks, former.schemaId, target.id());
            if (source.root().equals(tag)) {
                migrateNode(former.fields, "", tag, source, target, root, feedback);
            } else {
                feedback.keep("", former.fields, "Root type changed");
                if (selected == null) return new Result<>(null, former, feedback);
            }
            if (selected != null) selected.migrate(builder, former, feedback);
            if (!feedback.failed) return new Result<>(freeze.apply(builder), former, feedback);
        } catch (RuntimeException e) {
            feedback.error("", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        feedback.keep("", former.fields, "Migration incomplete; full source retained");
        return new Result<>(null, former, feedback);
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

    private static String[] required(GraphManifest schema, String tag) {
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
                Object result = convert(before.kind, after.kind, value);
                if (result == null) feedback.keep(location, value, "Cannot convert " + before.kind.wire + " to " + after.kind.wire);
                else {
                    output.set(name, result);
                    if (before.kind == Kind.STRING && after.kind == Kind.INTEGER && !result.toString().equals(value)) {
                        feedback.keep(location, value, "Converted integer; preserved original spelling");
                    }
                }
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
