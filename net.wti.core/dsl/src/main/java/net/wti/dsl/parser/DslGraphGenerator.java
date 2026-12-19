package net.wti.dsl.parser;

import net.wti.dsl.schema.DslSchema;
import net.wti.dsl.schema.DslSchemaAttribute;
import net.wti.dsl.schema.DslSchemaCompiler;
import net.wti.dsl.schema.DslSchemaElement;
import net.wti.dsl.type.DslType;
import net.wti.dsl.type.DslTypeBoolean;
import net.wti.dsl.type.DslTypeInteger;
import net.wti.dsl.type.DslTypeMany;
import net.wti.dsl.type.DslTypeString;
import net.wti.lang.parser.ast.expr.BooleanLiteralExpr;
import net.wti.lang.parser.ast.expr.Expression;
import net.wti.lang.parser.ast.expr.IntegerLiteralExpr;
import net.wti.lang.parser.ast.expr.StringLiteralExpr;
import xapi.dev.source.ClassBuffer;
import xapi.dev.source.MethodBuffer;
import xapi.dev.source.SourceBuilder;

import javax.lang.model.SourceVersion;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Emits Java 8 element values and fluent builders from a parsed DSL definition.
 * The first subset supports string, bool, integer, and homogeneous lists of those
 * types. Scalar literal defaults are supported; unsupported schema constructs fail
 * before output is written. This does not decode instance ASTs or resolve references.
 */
public final class DslGraphGenerator {

    public void generate(final DslModel model, final Path outputDir) throws IOException {
        Objects.requireNonNull(outputDir, "outputDir");
        final DslSchema schema = new DslSchemaCompiler().compile(model);
        final String packageName = schema.getPackageName() + ".graph";
        for (String segment : packageName.split("\\.", -1)) {
            if (!segment.matches("[A-Za-z_][A-Za-z0-9_]*") || SourceVersion.isKeyword(segment)) {
                throw new IllegalArgumentException("Invalid Java package: " + packageName);
            }
        }
        if (packageName.startsWith("java.")) {
            throw new IllegalArgumentException("Reserved Java package: " + packageName);
        }

        final Map<String, String> output = new LinkedHashMap<>();
        for (DslSchemaElement element : schema.getElements().values()) {
            if (!element.getChildrenByTag().isEmpty()) {
                throw new IllegalArgumentException("Child declarations not supported on " + element.getTagName());
            }
            final String name = suffix(element.getTagName()) + "El";
            final List<Field> fields = new ArrayList<>();
            final Set<String> names = new LinkedHashSet<>();
            for (DslSchemaAttribute attribute : element.getAttributesByName().values()) {
                final String suffix = suffix(attribute.getName());
                if ("Class".equals(suffix) || !names.add(suffix)) {
                    throw new IllegalArgumentException("Conflicting generated member: " + attribute.getName());
                }
                fields.add(new Field(suffix, attribute));
            }
            if (fields.size() > 254) {
                throw new IllegalArgumentException("Too many fields on " + element.getTagName());
            }
            if (output.containsKey(name + ".java")) {
                throw new IllegalArgumentException("Conflicting generated class: " + name);
            }
            output.put(name + ".java", valueClass(packageName, name, fields));
            output.put(name + "Builder.java", builderClass(packageName, name, fields));
        }

        final Path directory = outputDir.resolve(packageName.replace('.', '/'));
        Files.createDirectories(directory);
        for (Map.Entry<String, String> file : output.entrySet()) {
            Files.write(directory.resolve(file.getKey()), file.getValue().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static SourceBuilder<Void> source(final String packageName, final String name) {
        final SourceBuilder<Void> out = new SourceBuilder<>();
        out.setPackage(packageName);
        out.setClassDefinition("public final class " + name + " {", false);
        return out;
    }

    private static String valueClass(final String pkg, final String name, final List<Field> fields) {
        final SourceBuilder<Void> out = source(pkg, name);
        final ClassBuffer cls = out.getClassBuffer();
        final MethodBuffer ctor = cls.createConstructor(0);
        for (Field field : fields) {
            cls.createField(field.type, field.name, Modifier.PRIVATE | Modifier.FINAL);
            ctor.addParameter(field.type, field.name);
            if (field.required) {
                ctor.println("if (" + field.name + " == null) throw new IllegalStateException("
                    + quote("Missing required attribute: " + field.attributeName) + ");");
            }
            if (field.list) {
                ctor.println("this." + field.name + " = " + field.name + " == null ? null"
                    + " : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(" + field.name + "));");
            } else {
                ctor.println("this." + field.name + " = " + field.name + ";");
            }
            cls.createMethod(Modifier.PUBLIC, field.type, "get" + field.suffix)
                .println("return " + field.name + ";");
        }
        return out.toSource();
    }

    private static String builderClass(final String pkg, final String name, final List<Field> fields) {
        final String builder = name + "Builder";
        final SourceBuilder<Void> out = source(pkg, builder);
        final ClassBuffer cls = out.getClassBuffer();
        final StringBuilder args = new StringBuilder();
        for (Field field : fields) {
            if (args.length() != 0) {
                args.append(", ");
            }
            args.append(field.name);
            if (field.initializer == null) {
                cls.createField(field.type, field.name, Modifier.PRIVATE);
            } else {
                cls.createField(field.type, field.name, Modifier.PRIVATE).setInitializer(field.initializer);
            }
            final MethodBuffer setter = cls.createMethod(Modifier.PUBLIC, builder, "set" + field.suffix);
            setter.addParameter(field.type, "value");
            setter.println("this." + field.name + " = value;");
            setter.println("return this;");
        }
        cls.createMethod(Modifier.PUBLIC, name, "build").println("return new " + name + "(" + args + ");");
        return out.toSource();
    }

    private static String suffix(final String name) {
        if (!name.matches("[A-Za-z][A-Za-z0-9]*(?:[-_][A-Za-z0-9]+)*")) {
            throw new IllegalArgumentException("Cannot map DSL name to Java identifier: " + name);
        }
        final StringBuilder out = new StringBuilder();
        for (String piece : name.split("[-_]")) {
            out.append(Character.toUpperCase(piece.charAt(0))).append(piece.substring(1));
        }
        return out.toString();
    }

    private static String scalar(final DslType type, final String field) {
        if (type instanceof DslTypeString) {
            return "String";
        }
        if (type instanceof DslTypeBoolean) {
            return "Boolean";
        }
        if (type instanceof DslTypeInteger) {
            return "Integer";
        }
        throw new IllegalArgumentException("Unsupported DSL field type for " + field + ": "
            + type.getClass().getSimpleName());
    }

    private static String literal(final DslSchemaAttribute attr) {
        final Expression expression = attr.getDefaultValueExpr();
        if (expression == null) {
            return null;
        }
        if (attr.getType() instanceof DslTypeString && expression.getClass() == StringLiteralExpr.class) {
            return quote(decodeString(((StringLiteralExpr) expression).getValue()));
        }
        if (attr.getType() instanceof DslTypeBoolean && expression instanceof BooleanLiteralExpr) {
            return Boolean.toString(((BooleanLiteralExpr) expression).getValue());
        }
        if (attr.getType() instanceof DslTypeInteger && expression instanceof IntegerLiteralExpr) {
            final String source = ((IntegerLiteralExpr) expression).getValue();
            if (source.matches("0|[1-9][0-9]*")) {
                try {
                    return Integer.toString(Integer.parseInt(source));
                } catch (NumberFormatException ignored) {
                    // Not a supported int literal.
                }
            }
        }
        throw new IllegalArgumentException("Unsupported literal default for " + attr.getName());
    }

    private static String decodeString(final String source) {
        final StringBuilder out = new StringBuilder();
        for (int i = 0; i < source.length(); i++) {
            final char ch = source.charAt(i);
            if (ch != '\\') {
                out.append(ch);
                continue;
            }
            if (++i == source.length()) {
                throw new IllegalArgumentException("Incomplete string literal escape");
            }
            final char escape = source.charAt(i);
            switch (escape) {
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'f': out.append('\f'); break;
                case 'b': out.append('\b'); break;
                case '\\': case '"': case '\'': out.append(escape); break;
                case 'u':
                    if (i + 4 >= source.length() || !source.substring(i + 1, i + 5).matches("[0-9a-fA-F]{4}")) {
                        throw new IllegalArgumentException("Invalid Unicode string escape");
                    }
                    out.append((char) Integer.parseInt(source.substring(i + 1, i + 5), 16));
                    i += 4;
                    break;
                default:
                    if (escape < '0' || escape > '7') {
                        throw new IllegalArgumentException("Unsupported string literal escape");
                    }
                    int value = escape - '0';
                    final int limit = escape <= '3' ? 2 : 1;
                    for (int j = 0; j < limit && i + 1 < source.length(); j++) {
                        final char digit = source.charAt(i + 1);
                        if (digit < '0' || digit > '7') {
                            break;
                        }
                        ++i;
                        value = value * 8 + digit - '0';
                    }
                    out.append((char) value);
            }
        }
        return out.toString();
    }

    private static String quote(final String value) {
        final StringBuilder result = new StringBuilder().append('"');
        for (int i = 0; i < value.length(); i++) {
            final char ch = value.charAt(i);
            if (ch == '"' || ch == '\\') {
                result.append('\\').append(ch);
            } else if (ch < 32 || ch == 127) {
                result.append('\\').append((char) ('0' + (ch >> 6)))
                    .append((char) ('0' + ((ch >> 3) & 7))).append((char) ('0' + (ch & 7)));
            } else if (Character.isSurrogate(ch)) {
                result.append(String.format("\\u%04x", (int) ch));
            } else {
                result.append(ch);
            }
        }
        return result.append('"').toString();
    }

    private static final class Field {
        private final String suffix;
        private final String name;
        private final String attributeName;
        private final String type;
        private final boolean list;
        private final boolean required;
        private final String initializer;

        private Field(final String suffix, final DslSchemaAttribute attr) {
            this.suffix = suffix;
            name = "value" + suffix;
            attributeName = attr.getName();
            required = attr.isRequired();
            final DslType dslType = attr.getType();
            list = dslType instanceof DslTypeMany;
            if (list) {
                final List<DslType> choices = ((DslTypeMany) dslType).getItemChoices();
                if (choices.size() != 1) {
                    throw new IllegalArgumentException("Expected one list item type for " + attributeName);
                }
                type = "java.util.List<" + scalar(choices.get(0), attributeName) + ">";
            } else {
                type = scalar(dslType, attributeName);
            }
            initializer = literal(attr);
        }
    }
}
