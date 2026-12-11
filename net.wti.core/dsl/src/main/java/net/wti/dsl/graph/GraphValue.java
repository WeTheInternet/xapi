package net.wti.dsl.graph;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Read access to a generated graph, including child roles in insertion order. */
public final class GraphValue {
    private final String tag;
    private final List<String> required;
    private final Map<String, Object> attributes;
    private final List<Edge> children;

    private GraphValue(String tag, List<String> required, Map<String, Object> attributes, List<Edge> children) {
        this.required = required;
        this.tag = tag;
        this.attributes = Collections.unmodifiableMap(attributes);
        this.children = Collections.unmodifiableList(children);
    }

    public String tag() { return tag; }
    public Map<String, Object> attributes() { return attributes; }
    public List<Edge> children() { return children; }

    public static final class Edge {
        public final String role;
        public final GraphValue value;

        private Edge(String role, GraphValue value) {
            this.role = role;
            this.value = value;
        }
    }

    /** A held list follows the lifetime (live or frozen) of this node. */
    public <T> List<T> children(String role, Function<GraphValue, T> wrap) {
        return Collections.unmodifiableList(new AbstractList<T>() {
            @Override public T get(int index) {
                int seen = 0;
                for (Edge edge : children) {
                    if (edge.role.equals(role) && seen++ == index) return wrap.apply(edge.value);
                }
                throw new IndexOutOfBoundsException(String.valueOf(index));
            }
            @Override public int size() {
                int count = 0;
                for (Edge edge : children) if (edge.role.equals(role)) count++;
                return count;
            }
        });
    }

    /** Builders own their children. Read handles cannot be converted back to builders. */
    public static final class Builder {
        private final Map<String, Object> attributes = new LinkedHashMap<>();
        private final List<Edge> edges = new ArrayList<>();
        private final List<Builder> builders = new ArrayList<>();
        private final GraphValue view;

        public Builder(String tag, String... required) {
            this(tag, Collections.unmodifiableList(Arrays.asList(required.clone())));
        }

        private Builder(String tag, List<String> required) {
            view = new GraphValue(tag, required, attributes, edges);
        }

        /** Start a separately owned editing session from a snapshot or live view. */
        public static Builder copyOf(GraphValue source) {
            Builder copy = new Builder(source.tag, source.required);
            copy.attributes.putAll(source.attributes);
            for (Edge edge : source.children) copy.attach(edge.role, copyOf(edge.value));
            return copy;
        }

        public GraphValue view() { return view; }

        public void set(String name, Object value) {
            if (value == null) attributes.remove(name);
            else if (value instanceof String || value instanceof Integer || value instanceof Boolean) {
                attributes.put(name, value);
            } else throw new IllegalArgumentException("Unsupported scalar for " + name);
        }

        public Builder add(String role, String tag, String... required) {
            return attach(role, new Builder(tag, required));
        }

        private Builder attach(String role, Builder child) {
            edges.add(new Edge(Objects.requireNonNull(role), child.view));
            builders.add(child);
            return child;
        }

        public Builder edit(String role, int index) {
            int seen = 0;
            for (int i = 0; i < edges.size(); i++) {
                if (edges.get(i).role.equals(role) && seen++ == index) return builders.get(i);
            }
            throw new IndexOutOfBoundsException(role + "[" + index + "]");
        }

        public GraphValue build() {
            for (String name : view.required) {
                if (!attributes.containsKey(name)) {
                    throw new IllegalStateException("Missing required " + view.tag + "." + name);
                }
            }
            List<Edge> frozen = new ArrayList<>(edges.size());
            for (int i = 0; i < edges.size(); i++) {
                frozen.add(new Edge(edges.get(i).role, builders.get(i).build()));
            }
            return new GraphValue(view.tag, view.required, new LinkedHashMap<>(attributes), frozen);
        }
    }
}
