package net.wti.dsl.schema;

import java.util.HashMap;
import java.util.Map;

/** A consumer-local directory of exact format labels and their schema identities. */
public final class GraphFormats {
    private final Map<String, GraphManifest> formats = new HashMap<>();

    public String register(String alias, GraphManifest schema) {
        return bind(alias, schema.id(), schema);
    }

    /** The consumer explicitly assigns a variant label to exactly one manifest. */
    public String registerVariant(String alias, String variant, GraphManifest schema) {
        if (!variant.matches("[a-z][a-z0-9]*(?:-[a-z0-9]+)*") || variant.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid variant " + variant);
        }
        return bind(alias, variant, schema);
    }

    private String bind(String alias, String suffix, GraphManifest schema) {
        if (!alias.matches("[a-z][a-z0-9]*")) throw new IllegalArgumentException("Invalid alias " + alias);
        String label = alias + "-" + suffix;
        GraphManifest previous = formats.putIfAbsent(label, schema);
        if (previous != null && !previous.id().equals(schema.id())) throw new IllegalArgumentException("Format already bound: " + label);
        return label;
    }

    /** Unknown labels have no implicit fallback. */
    public GraphManifest resolve(String label) { return formats.get(label); }
}
