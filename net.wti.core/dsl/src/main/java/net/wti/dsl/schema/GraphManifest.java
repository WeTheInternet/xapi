package net.wti.dsl.schema;

import net.wti.dsl.type.DslType;
import net.wti.dsl.type.DslTypeBoolean;
import net.wti.dsl.type.DslTypeElement;
import net.wti.dsl.type.DslTypeInteger;
import net.wti.dsl.type.DslTypeString;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/** Versioned wire schema for scalar attributes and ordered, repeated child roles. */
public final class GraphManifest {
    public enum Kind {
        STRING("string", "String"), INTEGER("int32", "Integer"), BOOLEAN("boolean", "Boolean"),
        CHILD("children", null);

        public final String wire;
        public final String javaType;
        Kind(String wire, String javaType) { this.wire = wire; this.javaType = javaType; }

        static Kind parse(String token) {
            for (Kind kind : values()) if (kind.wire.equals(token)) return kind;
            throw new IllegalArgumentException("Unknown wire type " + token);
        }
    }

    public static final class Field {
        public final String name;
        public final Kind kind;
        public final boolean required;
        public final String target;

        private Field(String name, Kind kind, boolean required, String target) {
            this.name = token(name);
            this.kind = kind;
            this.required = required;
            this.target = target;
        }
    }

    private final String root;
    private final Map<String, Map<String, Field>> elements;

    private GraphManifest(String root, Map<String, Map<String, Field>> source) {
        this.root = token(root);
        if (!source.containsKey(root)) throw new IllegalArgumentException("Unknown root " + root);
        Map<String, Map<String, Field>> copy = new TreeMap<>();
        for (Map.Entry<String, Map<String, Field>> e : source.entrySet()) {
            for (Field field : e.getValue().values()) {
                if (field.kind == Kind.CHILD && !source.containsKey(field.target)) {
                    throw new IllegalArgumentException("Unknown child type " + field.target);
                }
            }
            copy.put(token(e.getKey()), Collections.unmodifiableMap(new TreeMap<>(e.getValue())));
        }
        elements = Collections.unmodifiableMap(copy);
    }

    public String root() { return root; }
    public Map<String, Map<String, Field>> elements() { return elements; }

    private static String token(String name) {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9_-]*")) {
            throw new IllegalArgumentException("Invalid wire name " + name);
        }
        return name;
    }

    private static void add(Map<String, Field> fields, Field field) {
        if (fields.put(field.name, field) != null) throw new IllegalArgumentException("Duplicate field " + field.name);
    }

    public static GraphManifest from(DslSchema schema) {
        Map<String, Map<String, Field>> elements = new TreeMap<>();
        for (DslSchemaElement el : schema.getElements().values()) {
            Map<String, Field> fields = new TreeMap<>();
            for (DslSchemaAttribute attr : el.getAttributesByName().values()) {
                DslType type = attr.getType();
                Kind kind;
                if (type instanceof DslTypeString) kind = Kind.STRING;
                else if (type instanceof DslTypeInteger) kind = Kind.INTEGER;
                else if (type instanceof DslTypeBoolean) kind = Kind.BOOLEAN;
                else throw new IllegalArgumentException("Unsupported attribute type on " + el.getTagName() + "." + attr.getName());
                if (attr.getDefaultValueExpr() != null) throw new IllegalArgumentException("Unsupported default on " + attr.getName());
                add(fields, new Field(attr.getName(), kind, attr.isRequired(), null));
            }
            for (Map.Entry<String, DslType> edge : el.getChildrenByTag().entrySet()) {
                if (!(edge.getValue() instanceof DslTypeElement)) throw new IllegalArgumentException("Unsupported child " + edge.getKey());
                String tag = ((DslTypeElement) edge.getValue()).getElementTypeName();
                add(fields, new Field(edge.getKey(), Kind.CHILD, false, token(tag)));
            }
            elements.put(el.getTagName(), fields);
        }
        return new GraphManifest(schema.getRootTag(), elements);
    }

    /** ASCII tokens, one space between columns, UTF-8, LF including the final newline. */
    public String canonical() {
        StringBuilder out = new StringBuilder("xapi-graph 1\nroot ").append(root).append('\n');
        elements.forEach((tag, fields) -> {
            out.append("element ").append(tag).append('\n');
            fields.values().forEach(f -> out.append("field ").append(f.name).append(' ')
                    .append(f.kind.wire).append(' ').append(f.kind == Kind.CHILD ? f.target :
                            f.required ? "required" : "optional").append('\n'));
        });
        return out.toString();
    }

    public String id() {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(canonical().getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte b : bytes) out.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    public static GraphManifest parse(String text) {
        String[] lines = text.split("\n", -1);
        if (lines.length < 4 || !"xapi-graph 1".equals(lines[0]) || !lines[1].startsWith("root ")) {
            throw new IllegalArgumentException("Invalid manifest header");
        }
        Map<String, Map<String, Field>> elements = new TreeMap<>();
        Map<String, Field> fields = null;
        for (int i = 2; i < lines.length - 1; i++) {
            String[] p = lines[i].split(" ", -1);
            if (p.length == 2 && "element".equals(p[0])) {
                fields = new TreeMap<>();
                if (elements.put(token(p[1]), fields) != null) throw new IllegalArgumentException("Duplicate element " + p[1]);
            } else if (fields != null && p.length == 4 && "field".equals(p[0])) {
                Kind kind = Kind.parse(p[2]);
                if (kind != Kind.CHILD && !p[3].equals("required") && !p[3].equals("optional")) {
                    throw new IllegalArgumentException("Invalid presence " + p[3]);
                }
                add(fields, new Field(p[1], kind, kind != Kind.CHILD && "required".equals(p[3]),
                        kind == Kind.CHILD ? token(p[3]) : null));
            } else throw new IllegalArgumentException("Invalid manifest line " + (i + 1));
        }
        GraphManifest manifest = new GraphManifest(lines[1].substring(5), elements);
        if (!manifest.canonical().equals(text)) throw new IllegalArgumentException("Expected canonical manifest bytes");
        return manifest;
    }
}
