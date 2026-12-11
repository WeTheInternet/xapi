package example.consumer;

import example.catalog.SampleCatalogGraphFactory;
import example.catalog.SampleCatalogGraphFactory.CatalogEl;
import example.catalog.SampleCatalogGraphFactory.SampleEl;
import net.wti.dsl.graph.GraphValue;
import java.util.List;

/** Compiled with generated sources by the graph integration test. */
public final class CatalogConsumer {
    public static void main(String[] args) {
        CatalogEl.Builder editor = SampleCatalogGraphFactory.builder();
        CatalogEl live = editor.view();
        List<SampleEl> held = live.getEntry();
        editor.setTitle("Synthetic catalog");
        SampleEl.Builder item = editor.addEntry().setCount(3).setLabel("blue");
        SampleEl liveItem = held.get(0);
        CatalogEl frozen = editor.build();

        editor.editEntry(0).setCount(7);
        editor.addEntry().setCount(9);
        editor.setTitle("Edited catalog");
        check(held.size() == 2 && liveItem.getCount() == 7 && item.getCount() == 7);
        check(live.getTitle().equals("Edited catalog"));
        check(frozen.getTitle().equals("Synthetic catalog"));
        check(frozen.getEntry().size() == 1 && frozen.getEntry().get(0).getCount() == 3);
        CatalogEl.Builder draft = CatalogEl.Builder.copyOf(frozen);
        draft.editEntry(0).setCount(41);
        check(draft.build().getEntry().get(0).getCount() == 41 && frozen.getEntry().get(0).getCount() == 3);
        GraphValue.Edge edge = live.graph().children().get(0);
        check(edge.role.equals("entry") && edge.value.tag().equals("sample"));
        check(edge.value.attributes().get("count").equals(7));
        denied(() -> held.remove(0));
        denied(() -> edge.value.attributes().put("count", 33));
        denied(() -> frozen.graph().children().clear());
        for (java.lang.reflect.Method method : SampleEl.class.getMethods()) {
            check(!method.getName().startsWith("set") && !method.getReturnType().equals(SampleEl.Builder.class));
        }
        try {
            SampleCatalogGraphFactory.builder().build();
            throw new AssertionError("missing required title accepted");
        } catch (IllegalStateException expected) { check(expected.getMessage().contains("title")); }
        System.out.println("Graph consumer passed");
    }

    private static void check(boolean result) { if (!result) throw new AssertionError(); }
    private static void denied(Runnable mutation) {
        try { mutation.run(); }
        catch (UnsupportedOperationException expected) { return; }
        throw new AssertionError("mutation accepted");
    }
}
