package net.wti.dsl.parser;

import net.wti.dsl.schema.DslSchema;
import net.wti.dsl.schema.DslSchemaCompiler;
import net.wti.dsl.schema.GraphManifest;
import net.wti.dsl.schema.GraphManifest.Field;
import net.wti.dsl.schema.GraphManifest.Kind;
import net.wti.lang.parser.ast.expr.Expression;
import net.wti.lang.parser.ast.expr.JsonContainerExpr;
import net.wti.lang.parser.ast.expr.JsonPairExpr;
import net.wti.lang.parser.ast.expr.UiAttrExpr;
import net.wti.lang.parser.ast.expr.UiContainerExpr;
import xapi.dev.source.PrintBuffer;

import javax.lang.model.SourceVersion;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Emits one Java factory containing typed graph accessors and builders per DSL. */
public final class DslGraphGenerator {
    private final DslGraphMetaModelBuilder names = new DslGraphMetaModelBuilder();

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("Usage: DslGraphGenerator <schema.xapi> <output-directory>");
        DslModel model = new DslParser().parseUrl(Paths.get(args[0]).toUri().toURL());
        new DslGraphGenerator().generate(model, Paths.get(args[1]));
    }

    public void generate(DslModel model, Path output) throws IOException {
        validateDefinition(model.getRoot());
        DslSchema schema = new DslSchemaCompiler().compile(model);
        GraphManifest manifest = GraphManifest.from(schema);
        String pkg = schema.getPackageName();
        if (!SourceVersion.isName(pkg)) throw new IllegalArgumentException("Invalid Java package " + pkg);
        String factory = stem(schema.getName()) + "GraphFactory";
        String root = names.toElTypeName(manifest.root());
        PrintBuffer out = new PrintBuffer();
        out.println("package " + pkg + ";").println();
        out.println("import java.io.IOException;");
        out.println("import java.util.ArrayList;");
        out.println("import java.util.Collections;");
        out.println("import java.util.List;");
        out.println("import java.util.Collection;");
        out.println("import net.wti.dsl.schema.GraphManifest;");
        out.println("import net.wti.dsl.schema.GraphWire;");
        out.println("import net.wti.dsl.schema.GraphMigration;");
        out.println("import net.wti.dsl.graph.GraphValue;").println();
        out.println("public final class " + factory + " {").indent();
        out.println("private " + factory + "() {}");
        out.println("public static final String SCHEMA_ID = \"" + manifest.id() + "\";");
        out.println("public static " + root + ".Builder builder() { return new " + root + ".Builder(); }");
        String encoded = manifest.canonical().replace("\n", "\\n");
        out.println("public static final GraphManifest MANIFEST = GraphManifest.parse(\"" + encoded + "\");");
        out.println("public static GraphMigration.Result<" + root + "> migrate(GraphMigration.Former former,");
        out.println("        Collection<GraphManifest> known, Iterable<? extends GraphMigration.Hook<" + root + ".Builder>> hooks) {").indent();
        out.println("return GraphMigration.migrate(former, known, MANIFEST, " + root + ".Builder::new, " + root + ".Builder::build, hooks);");
        out.outdent().println("}");
        out.println("public static byte[] encodeNew(" + root + " value) throws IOException {").indent();
        out.println("return GraphWire.encode(MANIFEST, value.graph(), Collections.emptyList());");
        out.outdent().println("}");
        out.println("public static byte[] encode(GraphMigration.Result<" + root + "> result) throws IOException {").indent();
        out.println("if (result.current == null || !SCHEMA_ID.equals(result.targetId)) throw new IOException(\"No matching migrated graph\");");
        out.println("return GraphWire.encode(MANIFEST, result.current.graph(), result.retained);");
        out.outdent().println("}");
        out.println("public static GraphMigration.Result<" + root + "> decode(byte[] bytes, Collection<GraphManifest> known,");
        out.println("        Iterable<? extends GraphMigration.Hook<" + root + ".Builder>> hooks) throws IOException {").indent();
        out.println("List<GraphManifest> schemas = new ArrayList<>(known);");
        out.println("schemas.add(MANIFEST);");
        out.println("return migrate(GraphWire.decode(bytes, schemas), schemas, hooks);");
        out.outdent().println("}");
        Set<String> classes = new HashSet<>();
        for (Map.Entry<String, Map<String, Field>> el : manifest.elements().entrySet()) {
            String type = names.toElTypeName(el.getKey());
            if (!classes.add(type)) throw new IllegalArgumentException("Duplicate Java type " + type);
            emitElement(out, manifest, el.getKey(), type, el.getValue());
        }
        out.outdent().println("}");
        Path dir = output.resolve(pkg.replace('.', '/'));
        Files.createDirectories(dir);
        write(dir.resolve(manifest.id() + ".manifest"), manifest.canonical());
        write(dir.resolve(factory + ".java"), out.toSource());
    }

    // The shared compiler also serves tolerant AST tooling. A generated wire contract
    // must reject declarations that its projection would otherwise silently omit.
    private static void validateDefinition(UiContainerExpr root) {
        checkAttributes(root, "name", "package", "packageName", "rootTag", "version", "description", "elements", "attributes");
        checkFields(root, "attributes");
        Expression elements = root.getAttribute("elements").mapIfPresent(UiAttrExpr::getExpression).getOrNull();
        if (!(elements instanceof JsonContainerExpr) || !((JsonContainerExpr) elements).isArray()) {
            throw new IllegalArgumentException("Expected an array of element-def declarations");
        }
        for (Expression expr : ((JsonContainerExpr) elements).getValues()) {
            if (!(expr instanceof UiContainerExpr) || !"element-def".equals(((UiContainerExpr) expr).getName())) {
                throw new IllegalArgumentException("Expected element-def, found " + expr.toSource());
            }
            UiContainerExpr element = (UiContainerExpr) expr;
            checkAttributes(element, "name", "description", "attributes", "elements");
            checkFields(element, "attributes");
            checkFields(element, "elements");
        }
    }

    private static void checkAttributes(UiContainerExpr node, String... allowed) {
        if (node.getBody() != null && !node.getBody().getChildren().isEmpty()) {
            throw new IllegalArgumentException("Unsupported body on " + node.getName());
        }
        Set<String> seen = new HashSet<>();
        List<String> accepted = Arrays.asList(allowed);
        for (UiAttrExpr attr : node.getAttributes()) {
            String name = attr.getNameString();
            if (!accepted.contains(name) || !seen.add(name)) {
                throw new IllegalArgumentException("Unsupported or repeated " + node.getName() + "." + name);
            }
        }
    }

    private static void checkFields(UiContainerExpr owner, String attribute) {
        Expression expr = owner.getAttribute(attribute).mapIfPresent(UiAttrExpr::getExpression).getOrNull();
        if (expr == null) return;
        if (!(expr instanceof JsonContainerExpr) || ((JsonContainerExpr) expr).isArray()) {
            throw new IllegalArgumentException("Expected a field map for " + owner.getName() + "." + attribute);
        }
        Set<String> names = new HashSet<>();
        for (JsonPairExpr pair : ((JsonContainerExpr) expr).getPairs()) {
            if (!names.add(pair.getKeyString())) throw new IllegalArgumentException("Duplicate field " + pair.getKeyString());
            Expression value = pair.getValueExpr();
            if (value instanceof UiContainerExpr) {
                UiContainerExpr type = (UiContainerExpr) value;
                if ("elements".equals(attribute)) checkAttributes(type, "name");
                else {
                    checkAttributes(type, "required", "default");
                    if (type.hasAttribute("required")) {
                        String required = type.getAttributeRequiredString("required");
                        if (!"true".equals(required) && !"false".equals(required)) {
                            throw new IllegalArgumentException("Invalid required value on " + pair.getKeyString());
                        }
                    }
                }
            }
        }
    }

    private String stem(String name) {
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]*")) throw new IllegalArgumentException("Unsupported name " + name);
        String type = names.toElTypeName(name);
        return type.substring(0, type.length() - 2);
    }

    private static String constructorArgs(String tag, Map<String, Field> fields) {
        StringBuilder args = new StringBuilder("\"").append(tag).append('"');
        for (Field field : fields.values()) {
            if (field.required) args.append(", \"").append(field.name).append('"');
        }
        return args.toString();
    }

    private void emitElement(PrintBuffer out, GraphManifest manifest, String tag, String type, Map<String, Field> fields) {
        out.println().println("public static final class " + type + " {").indent();
        out.println("private final GraphValue node;");
        out.println("private " + type + "(GraphValue node) { this.node = node; }");
        out.println("public GraphValue graph() { return node; }");
        Set<String> properties = new HashSet<>();
        for (Field f : fields.values()) {
            String suffix = stem(f.name);
            if ("Class".equals(suffix) || !properties.add(suffix)) throw new IllegalArgumentException("Getter collision on " + tag + "." + f.name);
            if (f.kind == Kind.CHILD) {
                String child = names.toElTypeName(f.target);
                out.println("public List<" + child + "> get" + suffix + "() { return node.children(\"" + f.name + "\", " + child + "::new); }");
            } else {
                out.println("public " + f.kind.javaType + " get" + suffix + "() { return (" + f.kind.javaType + ") node.attributes().get(\"" + f.name + "\"); }");
            }
        }
        out.println().println("public static final class Builder {").indent();
        out.println("private final GraphValue.Builder node;");
        out.println("public Builder() { this(new GraphValue.Builder(" + constructorArgs(tag, fields) + ")); }");
        out.println("private Builder(GraphValue.Builder node) { this.node = node; }");
        out.println("public static Builder copyOf(" + type + " source) { return new Builder(GraphValue.Builder.copyOf(source.node)); }");
        out.println("public " + type + " view() { return new " + type + "(node.view()); }");
        out.println("public " + type + " build() { return new " + type + "(node.build()); }");
        for (Field f : fields.values()) {
            String suffix = stem(f.name);
            if (f.kind == Kind.CHILD) {
                String builder = names.toElTypeName(f.target) + ".Builder";
                String args = constructorArgs(f.target, manifest.elements().get(f.target));
                out.println("public " + builder + " add" + suffix + "() { return new " + builder + "(node.add(\"" + f.name + "\", " + args + ")); }");
                out.println("public " + builder + " edit" + suffix + "(int index) { return new " + builder + "(node.edit(\"" + f.name + "\", index)); }");
            } else {
                out.println("public " + f.kind.javaType + " get" + suffix + "() { return view().get" + suffix + "(); }");
                out.println("public Builder set" + suffix + "(" + f.kind.javaType + " value) { node.set(\"" + f.name + "\", value); return this; }");
            }
        }
        out.outdent().println("}");
        out.outdent().println("}");
    }

    private static void write(Path dest, String content) throws IOException {
        Path temp = Files.createTempFile(dest.getParent(), dest.getFileName().toString(), ".tmp");
        try {
            Files.write(temp, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temp); }
    }
}
