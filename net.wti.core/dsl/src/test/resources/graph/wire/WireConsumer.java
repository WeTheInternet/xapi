package example.consumer;

import example.wire.CountedCatalogGraphFactory;
import example.wire.FlaggedCatalogGraphFactory;
import example.wire.SourceCatalogGraphFactory;
import net.wti.dsl.graph.GraphValue;
import net.wti.dsl.schema.GraphManifest;
import net.wti.dsl.schema.GraphMigration;
import net.wti.dsl.schema.GraphWire;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** An ordinary Java caller of three generated schema revisions. */
public final class WireConsumer {
    public static void main(String[] args) throws Exception {
        GraphManifest source = SourceCatalogGraphFactory.MANIFEST;
        GraphManifest counted = CountedCatalogGraphFactory.MANIFEST;
        GraphManifest flagged = FlaggedCatalogGraphFactory.MANIFEST;
        List<GraphManifest> known = Arrays.asList(source, counted, flagged);
        byte[] input = SourceCatalogGraphFactory.encodeNew(catalog(false).build());
        check(Arrays.equals(input, SourceCatalogGraphFactory.encodeNew(catalog(true).build())), "attribute insertion order");
        check(Arrays.equals(input, SourceCatalogGraphFactory.encode(
                SourceCatalogGraphFactory.decode(input, Collections.emptyList(), Collections.emptyList()))), "same schema bytes");

        GraphMigration.Result<CountedCatalogGraphFactory.CatalogEl> first =
                CountedCatalogGraphFactory.decode(input, known, Collections.emptyList());
        check(first.current.getLeft().get(0).getAmount() == 7, "first conversion");
        check(roles(first.current.graph()).equals(Arrays.asList("left", "right", "left")), "first edge order");
        check(roles(first.current.getLeft().get(0).graph()).equals(Arrays.asList("right", "left", "right")), "nested order");
        byte[] intermediate = CountedCatalogGraphFactory.encode(first);
        GraphMigration.Result<FlaggedCatalogGraphFactory.CatalogEl> second =
                FlaggedCatalogGraphFactory.decode(intermediate, known, Collections.emptyList());
        check(second.current.getLeft().get(0).getAmount() == null, "unsupported value remains absent");
        check(roles(second.current.graph()).equals(Arrays.asList("left", "right", "left")), "second edge order");
        check(second.current.getLeft().get(1).getMemo().equals("last"), "same-role sibling order");
        String path = "/edges/0/attributes/amount";
        List<GraphMigration.Retained> collisions = second.retained.stream()
                .filter(loss -> path.equals(loss.pointer)).collect(Collectors.toList());
        check(collisions.size() == 2, "two losses at identical pointer");
        check(collisions.get(0).schemaId.equals(source.id()) && collisions.get(0).value.equals("+007"), "first origin");
        check(collisions.get(1).schemaId.equals(counted.id()) && collisions.get(1).value.equals(7), "second origin");
        check(!collisions.get(1).reason.isEmpty() && collisions.get(1).space == GraphMigration.PointerSpace.GRAPH, "wire provenance");
        GraphMigration.Retained removed = second.retained.stream().filter(l -> "/edges/3".equals(l.pointer)).findFirst().get();
        Map<?, ?> record = (Map<?, ?>) removed.value;
        check(record.get("role").equals("retired") && record.get("tag").equals("sample"), "removed role and tag");
        List<?> children = (List<?>) record.get("edges");
        check(children.size() == 3 && ((Map<?, ?>) children.get(1)).get("role").equals("left"), "removed subtree order");
        byte[] finalBytes = FlaggedCatalogGraphFactory.encode(second);
        GraphMigration.Result<FlaggedCatalogGraphFactory.CatalogEl> back =
                FlaggedCatalogGraphFactory.decode(finalBytes, known, Collections.emptyList());
        check(back.retained.size() == second.retained.size(), "same-schema decode retains all extras");
        check(Arrays.equals(finalBytes, FlaggedCatalogGraphFactory.encode(back)), "second-hop bytes stable");
        check(Arrays.equals(finalBytes, FlaggedCatalogGraphFactory.encode(FlaggedCatalogGraphFactory.decode(
                CountedCatalogGraphFactory.encode(CountedCatalogGraphFactory.decode(
                        SourceCatalogGraphFactory.encodeNew(catalog(true).build()), known, Collections.emptyList())),
                known, Collections.emptyList()))), "independent migration reproducibility");

        byte[] legacy = legacyExtras(source, false);
        check(Arrays.equals(legacy, legacyExtras(source, true)), "canonical nested extras and pointers");
        GraphMigration.Result<CountedCatalogGraphFactory.CatalogEl> next =
                CountedCatalogGraphFactory.decode(legacy, known, Collections.emptyList());
        GraphMigration.Result<FlaggedCatalogGraphFactory.CatalogEl> last =
                FlaggedCatalogGraphFactory.decode(CountedCatalogGraphFactory.encode(next), known, Collections.emptyList());
        GraphMigration.Retained nested = last.retained.stream().filter(e -> "/a~1b~0c".equals(e.pointer)).findFirst().get();
        check(nested.space == GraphMigration.PointerSpace.FIELDS, "legacy pointer provenance");
        Map<?, ?> data = (Map<?, ?>) nested.value;
        List<?> scalars = (List<?>) data.get("scalars");
        check(scalars.equals(Arrays.asList(null, true, (byte) 1, (short) 2, 3, 4L,
                -0.0f, Double.longBitsToDouble(0x7ff8000000000001L), new BigInteger("987654321098765432109876543210"),
                new BigDecimal("1.2300"), "text\u0000")), "scalar type and scale");
        check(Double.doubleToRawLongBits((Double) scalars.get(7)) == 0x7ff8000000000001L, "raw NaN bits");
        check(last.retained.stream().anyMatch(e -> "/a~01b~0c".equals(e.pointer)), "literal escape pointer");

        goldenAndMalformedVectors(known);
        byte[] unknown = input.clone();
        unknown[4] ^= 32;
        reject(unknown, known, "Unknown graph schema");
        byte[] badVersion = input.clone();
        badVersion[3]++;
        reject(badVersion, known, "version");
        reject(Arrays.copyOf(input, input.length - 1), known, null);
        reject(Arrays.copyOf(input, input.length + 1), known, "Trailing");
        byte[] badName = input.clone();
        // 4 magic + 32 digest + 4 attribute count + 2 UTF length. First key is title.
        badName[42] = 'X';
        reject(badName, known, "Unexpected graph field");
        try {
            GraphWire.encode(source, new GraphValue.Builder("catalog").build(), Collections.emptyList());
            throw new AssertionError("missing required title");
        } catch (IOException expected) { check(expected.getMessage().contains("required"), "required diagnostic"); }
        System.out.println("Wire round trip passed");
    }

    private static void goldenAndMalformedVectors(List<GraphManifest> known) throws Exception {
        String origin = "d00cf92ce3e7a40928b6f1ca424ce76feddf10ced7b8f9157ce8effd232a5ef0";
        String header = "58475731" + origin;
        String scalar = "00057469746c65000141"; // UTF title, UTF A
        String node = "00000001" + scalar + "00000000";
        byte[] golden = hex(header + node + "00000000");
        check(Arrays.equals(golden, SourceCatalogGraphFactory.encodeNew(
                SourceCatalogGraphFactory.builder().setTitle("A").build())), "pinned wire bytes");
        check(SourceCatalogGraphFactory.decode(golden, known, Collections.emptyList()).current.getTitle().equals("A"), "pinned decode");
        reject(hex(header + "00000002" + scalar + scalar + "0000000000000000"), known, "Duplicate scalar");
        reject(hex(header + "000000000000000000000000"), known, "Missing required field");
        reject(hex(header + "7fffffff"), known, "collection size");
        // A framed but noncanonical two-byte spelling of ASCII A.
        reject(hex(header + "0000000100057469746c650002c1810000000000000000"), known, "Noncanonical");
        String pointerAndReason = "00022f78000172"; // UTF /x, UTF r
        String loss = origin + "01" + pointerAndReason;
        reject(hex(header + node + "00000001" + loss + "7f"), known, "Unknown retained value tag");
        reject(hex(header + node + "00000001" + origin + "0100027e7800017200"), known, "JSON Pointer");

        // Same hash AND pointer, two separate values. Both list entries must remain visible and encodable.
        byte[] repeats = hex(header + node + "00000002" + loss + "00" + loss + "0500000001");
        GraphMigration.Result<SourceCatalogGraphFactory.CatalogEl> result =
                SourceCatalogGraphFactory.decode(repeats, known, Collections.emptyList());
        check(result.retained.size() == 2 && result.retained.get(0).value == null &&
                result.retained.get(1).value.equals(1), "same-origin pointer collision");
        check(Arrays.equals(repeats, SourceCatalogGraphFactory.encode(result)), "same-origin repeats round trip");
    }

    private static byte[] hex(String encoded) {
        byte[] bytes = new byte[encoded.length() / 2];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(encoded.substring(i * 2, i * 2 + 2), 16);
        return bytes;
    }

    private static SourceCatalogGraphFactory.CatalogEl.Builder catalog(boolean reverse) {
        SourceCatalogGraphFactory.CatalogEl.Builder root = SourceCatalogGraphFactory.builder();
        if (reverse) root.setZone("north").setTitle("catalog"); else root.setTitle("catalog").setZone("north");
        SourceCatalogGraphFactory.SampleEl.Builder first = root.addLeft().setAmount("+007");
        first.addRight(); first.addLeft(); first.addRight();
        root.addRight().setMemo("between");
        root.addLeft().setMemo("last");
        SourceCatalogGraphFactory.SampleEl.Builder removed = root.addRetired();
        removed.addRight(); removed.addLeft(); removed.addRight();
        return root;
    }

    private static byte[] legacyExtras(GraphManifest source, boolean reverse) throws Exception {
        List<Object> scalars = Arrays.asList(null, true, (byte) 1, (short) 2, 3, 4L,
                -0.0f, Double.longBitsToDouble(0x7ff8000000000001L), new BigInteger("987654321098765432109876543210"),
                new BigDecimal("1.2300"), "text\u0000");
        Map<String, Object> nested = new LinkedHashMap<>();
        if (reverse) nested.put("empty", Collections.emptyMap());
        nested.put("scalars", scalars);
        nested.put("empty", Collections.emptyMap());
        Map<String, Object> raw = new LinkedHashMap<>();
        if (reverse) raw.put("a~1b~c", null);
        raw.put("title", "catalog"); raw.put("a/b~c", nested); raw.put("a~1b~c", null);
        return SourceCatalogGraphFactory.encode(SourceCatalogGraphFactory.migrate(
                new GraphMigration.Former(source.id(), raw), Collections.singletonList(source), Collections.emptyList()));
    }

    private static List<String> roles(GraphValue value) {
        List<String> roles = new ArrayList<>();
        for (GraphValue.Edge edge : value.children()) roles.add(edge.role);
        return roles;
    }

    private static void reject(byte[] input, List<GraphManifest> known, String message) throws Exception {
        byte[] before = input.clone();
        try {
            FlaggedCatalogGraphFactory.decode(input, known, Collections.emptyList());
            throw new AssertionError("invalid payload accepted");
        } catch (IOException expected) {
            if (message != null) check(expected.getMessage().contains(message), "expected " + message);
            check(Arrays.equals(before, input), "rejected bytes recoverable");
        }
    }

    private static void check(boolean value, String test) { if (!value) throw new AssertionError(test); }
}
