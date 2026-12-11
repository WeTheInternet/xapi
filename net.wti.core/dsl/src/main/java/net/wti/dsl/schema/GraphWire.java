package net.wti.dsl.schema;

import net.wti.dsl.graph.GraphValue;
import net.wti.dsl.schema.GraphManifest.Field;
import net.wti.dsl.schema.GraphManifest.Kind;
import net.wti.dsl.schema.GraphMigration.Former;
import net.wti.dsl.schema.GraphMigration.Retained;
import net.wti.dsl.schema.GraphMigration.PointerSpace;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Standalone XGW1 envelope. The manifest ID determines all graph scalar and edge types. */
public final class GraphWire {
    private static final int MAGIC = 0x58475731;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_ITEMS = 65536;

    private GraphWire() {}

    public static byte[] encode(GraphManifest schema, GraphValue root, List<Retained> retained) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(MAGIC);
        writeId(out, schema.id());
        writeNode(out, schema, schema.root(), root, 0);
        count(out, retained.size());
        for (Retained loss : retained) {
            writeId(out, loss.schemaId);
            out.writeByte(loss.space == PointerSpace.FIELDS ? 0 : 1);
            out.writeUTF(loss.pointer);
            out.writeUTF(loss.reason);
            writeValue(out, loss.value, 0);
            checkSize(out);
        }
        return bytes.toByteArray();
    }

    /** Throws before returning a model for malformed or unrecognized bytes. Caller retains the input. */
    public static Former decode(byte[] bytes, Collection<GraphManifest> known) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("Envelope exceeds byte limit");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != MAGIC) throw new IOException("Unsupported graph envelope version");
        String id = readId(in);
        GraphManifest schema = null;
        for (GraphManifest candidate : known) if (id.equals(candidate.id())) schema = candidate;
        if (schema == null) throw new IOException("Unknown graph schema " + id);
        GraphValue.Builder root = new GraphValue.Builder(schema.root(), GraphMigration.required(schema, schema.root()));
        readNode(in, schema, schema.root(), root, 0);
        List<Retained> retained = new ArrayList<>();
        int losses = count(in);
        for (int i = 0; i < losses; i++) {
            String origin = readId(in);
            int space = in.readUnsignedByte();
            if (space > 1) throw new IOException("Unknown retained pointer space");
            String pointer = in.readUTF();
            if (!validPointer(pointer)) throw new IOException("Invalid retained JSON Pointer");
            retained.add(new Retained(origin, space == 0 ? PointerSpace.FIELDS : PointerSpace.GRAPH,
                    pointer, in.readUTF(), readValue(in, 0)));
        }
        if (in.available() != 0) throw new IOException("Trailing graph envelope bytes");
        GraphValue snapshot = root.build();
        // Modified UTF and integer byte strings have permissive JDK readers. Accept only canonical bytes.
        if (!Arrays.equals(bytes, encode(schema, snapshot, retained))) throw new IOException("Noncanonical graph envelope");
        return new Former(id, snapshot, retained);
    }

    private static boolean validPointer(String path) {
        if (path.isEmpty()) return true;
        if (path.charAt(0) != '/') return false;
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '~' && (++i == path.length() || (path.charAt(i) != '0' && path.charAt(i) != '1'))) return false;
        }
        return true;
    }

    private static void writeId(DataOutputStream out, String id) throws IOException {
        if (!id.matches("[0-9a-f]{64}")) throw new IOException("Expected canonical SHA-256 ID");
        for (int i = 0; i < id.length(); i += 2) out.writeByte(Integer.parseInt(id.substring(i, i + 2), 16));
    }

    private static String readId(DataInputStream in) throws IOException {
        StringBuilder id = new StringBuilder(64);
        for (int i = 0; i < 32; i++) {
            int b = in.readUnsignedByte();
            id.append(Character.forDigit(b >>> 4, 16)).append(Character.forDigit(b & 15, 16));
        }
        return id.toString();
    }

    private static void checkSize(DataOutputStream out) throws IOException {
        if (out.size() > MAX_BYTES) throw new IOException("Envelope exceeds byte limit");
    }

    private static void depth(int level) throws IOException {
        if (level > MAX_DEPTH) throw new IOException("Graph envelope exceeds nesting limit");
    }

    private static void count(DataOutputStream out, int n) throws IOException {
        if (n > MAX_ITEMS) throw new IOException("Collection exceeds item limit");
        out.writeInt(n);
        checkSize(out);
    }

    private static int count(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > MAX_ITEMS || n > in.available()) throw new IOException("Invalid collection size " + n);
        return n;
    }

    private static Field field(Map<String, Field> fields, String name, boolean child) throws IOException {
        Field f = fields.get(name);
        if (f == null || (f.kind == Kind.CHILD) != child) throw new IOException("Unexpected graph field " + name);
        return f;
    }

    private static void checkRequired(Map<String, Field> fields, Map<String, Object> attributes) throws IOException {
        for (Field f : fields.values()) if (f.required && !attributes.containsKey(f.name)) throw new IOException("Missing required field " + f.name);
    }

    private static void writeNode(DataOutputStream out, GraphManifest schema, String tag, GraphValue node, int level) throws IOException {
        depth(level);
        if (!tag.equals(node.tag())) throw new IOException("Expected child type " + tag);
        Map<String, Field> fields = schema.elements().get(tag);
        checkRequired(fields, node.attributes());
        count(out, node.attributes().size());
        for (Map.Entry<String, Object> attr : new TreeMap<>(node.attributes()).entrySet()) {
            Field f = field(fields, attr.getKey(), false);
            Object value = attr.getValue();
            out.writeUTF(f.name);
            if (f.kind == Kind.STRING && value instanceof String) out.writeUTF((String) value);
            else if (f.kind == Kind.INTEGER && value instanceof Integer) out.writeInt((Integer) value);
            else if (f.kind == Kind.BOOLEAN && value instanceof Boolean) out.writeBoolean((Boolean) value);
            else throw new IOException("Wrong scalar type at " + tag + "." + f.name);
            checkSize(out);
        }
        count(out, node.children().size());
        for (GraphValue.Edge edge : node.children()) {
            Field f = field(fields, edge.role, true);
            out.writeUTF(f.name);
            writeNode(out, schema, f.target, edge.value, level + 1);
        }
    }

    private static void readNode(DataInputStream in, GraphManifest schema, String tag, GraphValue.Builder node, int level) throws IOException {
        depth(level);
        Map<String, Field> fields = schema.elements().get(tag);
        int attributes = count(in);
        for (int i = 0; i < attributes; i++) {
            Field f = field(fields, in.readUTF(), false);
            if (node.view().attributes().containsKey(f.name)) throw new IOException("Duplicate scalar " + f.name);
            switch (f.kind) {
                case STRING: node.set(f.name, in.readUTF()); break;
                case INTEGER: node.set(f.name, in.readInt()); break;
                case BOOLEAN: node.set(f.name, in.readBoolean()); break;
                default: throw new IOException("Unsupported scalar " + f.name);
            }
        }
        checkRequired(fields, node.view().attributes());
        int edges = count(in);
        for (int i = 0; i < edges; i++) {
            Field f = field(fields, in.readUTF(), true);
            readNode(in, schema, f.target, node.add(f.name, f.target, GraphMigration.required(schema, f.target)), level + 1);
        }
    }

    // Explicit tags retain wrapper type, decimal scale, raw floating-point bits and nested nulls.
    private static void writeValue(DataOutputStream out, Object v, int level) throws IOException {
        depth(level);
        if (v == null) out.writeByte(0);
        else if (v instanceof Boolean) { out.writeByte(1); out.writeBoolean((Boolean) v); }
        else if (v instanceof String) { out.writeByte(2); out.writeUTF((String) v); }
        else if (v instanceof Byte) { out.writeByte(3); out.writeByte((Byte) v); }
        else if (v instanceof Short) { out.writeByte(4); out.writeShort((Short) v); }
        else if (v instanceof Integer) { out.writeByte(5); out.writeInt((Integer) v); }
        else if (v instanceof Long) { out.writeByte(6); out.writeLong((Long) v); }
        else if (v instanceof Float) { out.writeByte(7); out.writeInt(Float.floatToRawIntBits((Float) v)); }
        else if (v instanceof Double) { out.writeByte(8); out.writeLong(Double.doubleToRawLongBits((Double) v)); }
        else if (v instanceof BigInteger) { out.writeByte(9); writeInteger(out, (BigInteger) v); }
        else if (v instanceof BigDecimal) {
            BigDecimal decimal = (BigDecimal) v;
            out.writeByte(10);
            out.writeInt(decimal.scale());
            writeInteger(out, decimal.unscaledValue());
        } else if (v instanceof List<?>) {
            out.writeByte(11);
            List<?> list = (List<?>) v;
            count(out, list.size());
            for (Object item : list) writeValue(out, item, level + 1);
        } else if (v instanceof Map<?, ?>) {
            out.writeByte(12);
            Map<?, ?> map = (Map<?, ?>) v;
            count(out, map.size());
            // Retained values have already passed GraphMigration's string-keyed deep copy.
            List<String> keys = new ArrayList<>();
            for (Object key : map.keySet()) keys.add((String) key);
            Collections.sort(keys);
            for (String key : keys) {
                out.writeUTF(key);
                writeValue(out, map.get(key), level + 1);
            }
        } else throw new IOException("Unsupported retained value type " + v.getClass().getName());
        checkSize(out);
    }

    private static Object readValue(DataInputStream in, int level) throws IOException {
        depth(level);
        switch (in.readUnsignedByte()) {
            case 0: return null;
            case 1: return in.readBoolean();
            case 2: return in.readUTF();
            case 3: return in.readByte();
            case 4: return in.readShort();
            case 5: return in.readInt();
            case 6: return in.readLong();
            case 7: return Float.intBitsToFloat(in.readInt());
            case 8: return Double.longBitsToDouble(in.readLong());
            case 9: return readInteger(in);
            case 10:
                int scale = in.readInt();
                return new BigDecimal(readInteger(in), scale);
            case 11:
                List<Object> list = new ArrayList<>();
                int items = count(in);
                for (int i = 0; i < items; i++) list.add(readValue(in, level + 1));
                return list;
            case 12:
                Map<String, Object> map = new LinkedHashMap<>();
                int pairs = count(in);
                for (int i = 0; i < pairs; i++) {
                    String key = in.readUTF();
                    if (map.containsKey(key)) throw new IOException("Duplicate retained key " + key);
                    map.put(key, readValue(in, level + 1));
                }
                return map;
            default: throw new IOException("Unknown retained value tag");
        }
    }

    private static void writeInteger(DataOutputStream out, BigInteger n) throws IOException {
        if (n.bitLength() / 8 >= MAX_BYTES) throw new IOException("Retained integer exceeds byte limit");
        byte[] bytes = n.toByteArray();
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static BigInteger readInteger(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 1 || size > in.available()) throw new IOException("Invalid retained integer length");
        byte[] bytes = new byte[size];
        in.readFully(bytes);
        return new BigInteger(bytes);
    }
}
