package example.consumer;

import example.catalog.SampleCatalogGraphFactory;
import example.catalog.SampleCatalogGraphFactory.CatalogEl;
import net.wti.dsl.schema.GraphFormats;
import net.wti.dsl.schema.GraphManifest;
import net.wti.dsl.schema.GraphMigration;
import net.wti.dsl.schema.GraphMigration.Former;
import net.wti.dsl.schema.GraphMigration.Result;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class MigrationConsumer {
    private static final String PREVIOUS = "a4ed7aa4a7da0f45c1e248879dc11f01f54693ccd0ec0952d703122dfbe66345";

    @GraphMigration.ForSchemas(from = PREVIOUS, to = SampleCatalogGraphFactory.SCHEMA_ID)
    public static final class MigrateCaption implements GraphMigration.Hook<CatalogEl.Builder> {
        public void migrate(CatalogEl.Builder current, Former former, GraphMigration.Feedback feedback) {
            Map<?, ?> first = (Map<?, ?>) ((List<?>) former.fields.get("entry")).get(0);
            current.editEntry(0).setLabel((String) first.get("caption"));
            feedback.report("/entry/0/caption", "Copied caption to label");
        }
    }

    @GraphMigration.ForSchemas(from = PREVIOUS, to = SampleCatalogGraphFactory.SCHEMA_ID)
    public static final class Reject implements GraphMigration.Hook<CatalogEl.Builder> {
        public void migrate(CatalogEl.Builder current, Former former, GraphMigration.Feedback feedback) {
            current.setTitle("Partial result");
            feedback.error("/title", "Synthetic rejection");
        }
    }

    public static void main(String[] args) throws Exception {
        GraphManifest previous = GraphManifest.parse(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8));
        check(previous.id().equals(PREVIOUS));
        GraphManifest current = SampleCatalogGraphFactory.MANIFEST;
        GraphFormats formats = new GraphFormats();
        check(formats.register("qd", current).equals("qd-" + current.id()));
        check(formats.resolve(formats.register("qdr", previous)) == previous);
        check(formats.resolve(formats.register("qdwr", current)) == current);
        check(formats.registerVariant("qd", "test-1", previous).equals("qd-test-1"));
        try { formats.registerVariant("qd", "test-1", current); throw new AssertionError(); }
        catch (IllegalArgumentException expected) { check(formats.resolve("qd-test-1") == previous); }
        check(formats.resolve("qd-unknown") == null);

        Map<String, Object> first = new LinkedHashMap<>();
        first.put("count", "+003");
        first.put("caption", "blue");
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("title", "Synthetic catalog");
        input.put("entry", Arrays.asList(first, count("2147483648"), count("oops"), count("-2147483648"),
                count("2147483647"), count(null), count("7"), "malformed child"));
        input.put("a/b~c", Arrays.asList("keep", 11));
        Former former = new Former(previous.id(), input);
        first.put("caption", "changed outside");
        List<GraphManifest> known = Arrays.asList(previous, current);
        Result<CatalogEl> result = SampleCatalogGraphFactory.migrate(former, known, Collections.emptyList());
        check(result.current != null && result.current.getEntry().size() == 7);
        check(result.current.getEntry().get(0).getCount() == 3);
        check(result.current.getEntry().get(0).getLabel() == null && result.current.getEntry().get(0).getDescription() == null);
        check(result.current.getEntry().get(3).getCount() == Integer.MIN_VALUE);
        check(result.current.getEntry().get(4).getCount() == Integer.MAX_VALUE);
        check(result.current.getEntry().get(6).getCount() == 7 && !result.extras.containsKey("/entry/6/count"));
        check(result.extras.get("/entry/0/count").equals("+003"));
        check(result.extras.get("/entry/1/count").equals("2147483648"));
        check(result.extras.get("/entry/2/count").equals("oops"));
        check(result.extras.containsKey("/entry/5/count") && result.extras.get("/entry/5/count") == null);
        check(result.extras.get("/entry/7").equals("malformed child"));
        check(result.extras.get("/entry/0/caption").equals("blue"));
        check(result.extras.get("/a~1b~0c").equals(Arrays.asList("keep", 11)));
        check(result.diagnostics.size() == result.extras.size());

        Result<CatalogEl> custom = SampleCatalogGraphFactory.migrate(former, known, Collections.singletonList(new MigrateCaption()));
        check(custom.current.getEntry().get(0).getLabel().equals("blue"));
        check(custom.extras.get("/entry/0/caption").equals("blue"));
        check(custom.diagnostics.stream().anyMatch(s -> s.contains("Copied caption")));
        Result<CatalogEl> failed = SampleCatalogGraphFactory.migrate(former, known, Collections.singletonList(new Reject()));
        check(failed.current == null && failed.extras.get("").equals(former.fields));
        Result<CatalogEl> ambiguous = SampleCatalogGraphFactory.migrate(former, known, Arrays.asList(new Reject(), new MigrateCaption()));
        check(ambiguous.current == null && ambiguous.diagnostics.stream().anyMatch(s -> s.contains("Ambiguous")));
        Result<CatalogEl> unknown = SampleCatalogGraphFactory.migrate(new Former("unknown", input), known, Collections.emptyList());
        check(unknown.current == null && unknown.extras.get("").equals(input));
        check(unknown.diagnostics.get(0).contains("unknown"));
        System.out.println("Migration consumer passed");
    }

    private static Map<String, String> count(String value) { return Collections.singletonMap("count", value); }
    private static void check(boolean result) { if (!result) throw new AssertionError(); }
}
