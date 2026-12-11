# DSL graph generator handoff

The executable slice is on `work/dsl-graph-manifests`. Implementation and tests are pinned at `3fb9601f466f142b9ebedaf40d7b7296fa69f26d`, based on `ee0377b665eebe07e6f3fdefaac8a2893aa75b55`. The only later upstream main commit observed at verification was `d72233a3e08225e32c2a6aa4b6c098c18f51602b`, which added the bootstrap skill. This branch targets the standalone core build.

## Start here: schema in, Java out

Define the shape once in [`current.xapi`](../../net.wti.core/dsl/src/test/resources/graph/current.xapi). A catalog has a required title and can have repeated entries. Each entry can have an integer count and optional text.

```xml
<xapi-dsl
    name="sample-catalog"
    packageName="example.catalog"
    rootTag="catalog"
    elements=[
        <element-def
            name="catalog"
            attributes={
                title: <string required=true />
            }
            elements={
                entry: <element-ref name="sample" />
            }
        />,
        <element-def
            name="sample"
            attributes={
                count: <integer />,
                label: <string />,
                description: <string />
            }
        />
    ]
/>
```

From `net.wti.core/`, generate the Java source and a hash-named schema manifest:

```sh
./gradlew :xapi-dsl:generateGraph --args='src/test/resources/graph/current.xapi build/graph-proof/current'
```

The generated file is `example/catalog/SampleCatalogGraphFactory.java` under the output directory. It includes a getter-only `CatalogEl` and a mutable `CatalogEl.Builder`. Use the existing generated API like this:

```java
import example.catalog.SampleCatalogGraphFactory;
import example.catalog.SampleCatalogGraphFactory.CatalogEl;

// Inside a method:
CatalogEl.Builder editor = SampleCatalogGraphFactory.builder()
    .setTitle("My catalog");
editor.addEntry().setCount(3);

CatalogEl live = editor.view();       // read-only; follows the editor
CatalogEl snapshot = editor.build();  // read-only; independent copy
editor.editEntry(0).setCount(7);       // live sees 7; snapshot still sees 3
```

The **manifest** fingerprints the schema. **`XGW1`** is the binary envelope for a particular graph and its retained migration values. Neither replaces the human-editable `.xapi` source.

### Naming ideas, not yet implemented

- `SampleCatalogGraph.builder()` is shorter than `SampleCatalogGraphFactory.builder()` and fits a class that owns the generated graph API.
- `live()` or `liveView()` would make it explicit that a held reference follows later edits. `view()` alone does not tell the reader whether it tracks changes.
- Consider `freeze()` for an immutable result. Today's `build()` returns a detached snapshot and does **not** disable the editor; any rename should make that clear. If `build()` is reserved for mutable output, distinguish a mutable graph from an editor obtained with `builder()` or `copyOf(snapshot)`.

## Recovery

| Ref | Source and decision |
| --- | --- |
| `13092c71a9bea735d67a91133388379eba1f27b0` | Introduced the DSL generator family during the parser move to `net.wti.lang.parser`. See `net.wti.core/dsl/src/main/java/net/wti/dsl/parser/` for the parser and validator generator. |
| `806a6eab07d5dd3125687c92832bd95a8fab79f5` | Added the commented `DslGraphGenerator.generate(DslModel, Path)` sketch, graph metamodel, compiler, node builders, and the roadmap at `net.wti.core/dsl/src/main/META-INF/xapi/xapi-dsl.md`. The roadmap specifies a builder phase, typed getters and freezing. |
| `cd5d5ea369009129f7f3ce63c40b136d204a2fc1`, `cf3a44613f3d074263b6586c48b48ea13c2ccc97` | Follow-up DSL fixes. The graph emitter was still a stub at the selected main. |
| `ebc3ccad5123eb1dfb9d7044f6d428416aec7f8c` and selected main | Older model-backed UI generator history. `model/src/main/java/xapi/dev/model/ModelGenerator.java`, `xapi/model/api/ModelBuilder.java` and `xapi/model/api/ModelManifest.java` serve the runtime model family. That manifest carries serializer and field policy. Its binary format has a separate compatibility boundary. |

Inspected local refs, the MSI main and seed worktrees, Oldbox refs and its three registered worktrees, and the tracked DSL changes in the nine Oldbox stashes. Oldbox main was `2891514f41e84b2b4bda46bf9666ae18aaa98089`. The DSL path history on both hosts converged on the four commits above. No later implementation surfaced in those searches. Existing worktrees and stashes remained owner-managed. Generation now continues in the recovered class using `DslParser`, `DslSchemaCompiler`, the existing element-name conversion and XApi `PrintBuffer`.

## Run the synthetic consumer

From `net.wti.core/`, use the stock wrapper and its supported Java 17 launcher and Java 8 toolchain.

```sh
./gradlew :xapi-dsl:generateGraph --args='src/test/resources/graph/current.xapi build/graph-proof/current'
./gradlew :xapi-dsl:test --tests net.wti.dsl.parser.DslGraphGeneratorSpec
```

The generator writes a Java factory and a content-addressed manifest under the Java package in the output directory. The checked-in synthetic schemas, expected manifests and two Java consumers are in `dsl/src/test/resources/graph/`. The tests invoke the CLI, compile the generated class with the consumer sources and execute both consumers.

```java
CatalogEl.Builder editor = SampleCatalogGraphFactory.builder().setTitle("Synthetic catalog");
CatalogEl live = editor.view();
editor.addEntry().setCount(3);
CatalogEl snapshot = editor.build();
editor.editEntry(0).setCount(7);                  // live reads 7, snapshot reads 3
CatalogEl.Builder draft = CatalogEl.Builder.copyOf(snapshot);
draft.editEntry(0).setCount(11);                 // independent edit
```

Read access has no setter or path to the original builder. Held typed child lists and their elements follow edits through the live view. Building recursively validates required attributes and copies the owned graph. Generic traversal uses `graph().attributes()` and `graph().children()`, whose edges expose the role and child while retaining insertion order. The emitter supports strings, booleans, signed 32-bit integers, required fields and repeated named child roles. Unsupported field types, defaults, duplicate declarations and Java getter collisions fail during generation. Collections, generic JSON attributes, unions, user defaults, templates and arbitrary object references need further schema work. Builders are single-threaded.

## Identity and migration

The manifest grammar begins with `xapi-graph 1`. The root tag, ordered-child role declarations, target tags, field names, scalar kinds, and field presence are structural. Element and field declaration lines sort by wire name. The hash is full SHA-256 over UTF-8 bytes with LF and a final newline. Comments, source paths, field declaration order, Java package, generated Java spelling and external consumer labels do not enter the digest.

| Checked fixture | SHA-256 |
| --- | --- |
| `previous.manifest` | `a4ed7aa4a7da0f45c1e248879dc11f01f54693ccd0ec0952d703122dfbe66345` |
| `current.manifest` | `bacedf3ab6214192eb7baa32e0b95432db75dffb847c9dfbb9ff2f509ab312cb` |

`GraphFormats` binds a compact wire alias such as `qd`, `qdr` or `qdwr` to a manifest with an exact suffix. The portable label uses the full hash. A label such as `qd-test-1` requires an explicit consumer-local binding that rejects reassignment to another schema. Java naming stays in the generator. A short label alone supplies no format identity.

The generated factory accepts a `Former` wrapper around a source hash and decoded object, a collection of known manifests, and typed hook instances. Matching uses the computed manifest ID. The prototype wire object uses string keys, scalar values and arrays of child objects per role. It preserves order within each child array. A role-keyed object cannot encode arbitrary interleaving of different child roles. Wire decoding and compatibility with the existing XApi binary serializer are future work.

The migration result contains the getter-only current snapshot, the entire read-only former object, an extras map keyed by original JSON Pointer, and diagnostics. It maps exact field names recursively and checks both source and target types. Signed decimal strings convert only within the 32-bit range. A successful noncanonical spelling such as `+003` also remains in extras. Malformed children, invalid values, unknown fields, explicit empty child arrays and unresolved renames retain their source values with reasons. A caller persisting a migration must persist its extras as part of the result. Unknown hashes preserve the entire former object and produce no current model.

For complex changes, register a typed `GraphMigration.Hook<CatalogEl.Builder>` whose class carries `@ForSchemas(from=..., to=...)`. The generated entry point selects one exact pair. The hook receives the mutable current builder, deeply copied former data, and feedback for diagnostics or errors. Only a successfully validated snapshot is published. Duplicate matching hooks, reported errors, exceptions or a failed final build leave the full former data available. The example explicitly selects `caption` to `label` when `description` is also possible. The mechanical pass never guesses.

## Verification on Oldbox

- Both public Gradle generation commands completed. Each emitted hash-named manifest was byte-identical to its checked-in counterpart. With Temurin 8 `javac` and `java`, the generated current Java and both consumers compiled and printed `Graph consumer passed` and `Migration consumer passed`.
- The focused suite reported 9 tests, 0 skipped, 0 failures and 0 errors. Coverage includes nested live and frozen access, copied edits, mutation attempts, separate edits to type/presence/role, declaration reordering, package renames, deterministic source, ambiguous renames, invalid inputs, unknown hashes and hook errors.
- The full candidate DSL suite reported 36 tests and 3 failures. A separate pristine checkout at `ee0377b6` reported 27 tests and the same 3 failures. They were `DslTypeExprParserSpec` at lines 60 and 116 and `DslSchemaCompilerSpec` at line 140. This branch leaves those pre-existing parser cases open.
- All 13 feature files matched the bytes tested on Oldbox by SHA-256. The isolated core build required ordinary Gradle dependencies on the first run, then the final verification ran offline. No legacy bootstrap or consumer build was needed.

## Next slice recorded at b2701982

Add a round-trip wire envelope containing the schema identity, current graph and retained extras. Cover mixed-role ordering and a second migration of a record already carrying extras, including pointer collisions. Keep the binary Model serializer and its field policies explicit if a bridge is added. For subscriptions, the existing `Model.onChange` and `Model.onGlobalChange` in `model/src/main/java/xapi/model/api/Model.java` provide a lifecycle reference. The generated setter and child-insertion boundaries would be the places to record events. Delivery order, unsubscribe ownership and behavior for independent snapshots need a contract before implementing subscriptions.


## Ordered wire checkpoint

Commit `837b8585d2d304dc899713feb5af62dddb73e8a5` continues the published handoff at `b2701982965160a7c7400a6ccbabbfcbb6464184`. The generated factories now carry a synthetic graph across two structural migrations and back onto the wire. The standalone format version is `XGW1`. Each envelope stores the 32 raw bytes of its canonical manifest SHA-256. Consumers register former manifests by content and always know their generated current manifest.

```java
byte[] original = SourceCatalogGraphFactory.encodeNew(sourceSnapshot);
GraphMigration.Result<CountedCatalogGraphFactory.CatalogEl> first =
        CountedCatalogGraphFactory.decode(original, knownManifests, Collections.emptyList());
byte[] intermediate = CountedCatalogGraphFactory.encode(first);
GraphMigration.Result<FlaggedCatalogGraphFactory.CatalogEl> second =
        FlaggedCatalogGraphFactory.decode(intermediate, knownManifests, Collections.emptyList());
byte[] output = FlaggedCatalogGraphFactory.encode(second);
```

Use `encodeNew` to start a fresh document. `encode(result)` requires a successful migration and includes its full retained history. `result.current` is the typed snapshot. `result.extras` and `result.diagnostics` describe this hop. `result.retained` is an immutable list spanning hops. Each entry carries its source schema ID, pointer space, original JSON Pointer, reason and typed value. The pointer space identifies the role-grouped input accepted by `Former` or the ordered graph input. New loss entries sort by pointer within a hop. Earlier entries retain their order. Identical pointers, including repeated pointers from the same schema, keep separate records.

### Encoding and unsupported inputs

- The envelope consists of four magic bytes, the schema digest, a root node, and a counted list of retained records. Node attributes sort by name. Every node writes its child edges as a single sequence of role and child, including repeated roles. The registered manifest supplies each scalar kind and each role’s target tag.
- Retained values carry explicit scalar, list or map tags. String map keys sort in Java string order. Nulls, integral wrapper types, decimal scale, raw floating-point bits and nested list order survive a round trip. A removed child retains its role, tag, attributes and ordered subtree at its original edge ordinal.
- Counts and numeric fields are big-endian. Strings use Java data-stream modified UTF with a 65,535-byte encoded limit. The prototype also limits an envelope to 4 MiB, each collection to 65,536 entries, and nesting to depth 64 with the root at zero. Exceeding a limit produces an error. Unknown schema IDs, malformed values, duplicate keys, invalid pointers, noncanonical encodings and trailing bytes fail before decode returns a model. Callers can store or forward the unchanged input byte array for later recovery.
- The reusable boundary here is the existing DSL schema and migration API. The main-build `model/src/main/java/xapi/model/api/ModelSerializer.java` consumes XApi Model types and serialization contexts. `PrimitiveSerializer.java` defines individual scalar operations. The JRE-only `ModelTransactionCodec.java` frames transaction mutations and receipts. None defines an ordered DSL graph with migration extras. `GraphWire.java` therefore lives in the standalone core DSL module and uses Java 8 data streams. Legacy Model binary interoperability would require explicit field-policy mapping and verified binary fixtures.

### Reproduction and evidence

The synthetic inputs and standalone Java consumer are under `net.wti.core/dsl/src/test/resources/graph/wire/`. Run the following from `net.wti.core/` on the Java 17 Gradle launcher with the Java 8 toolchain.

```sh
for schema in source-catalog counted-catalog flagged-catalog
do
  ./gradlew :xapi-dsl:generateGraph --args="src/test/resources/graph/wire/$schema.xapi build/wire-proof/sources"
done
./gradlew :xapi-dsl:test --tests net.wti.dsl.parser.DslGraphGeneratorSpec
```

On Oldbox, all three public generation commands passed offline. Temurin 8 `javac` compiled the three generated factories and `WireConsumer.java`. Temurin 8 `java` printed `Wire round trip passed`. The focused suite passed 10 of 10 with zero skips. All eight changed implementation and fixture files matched the tested bytes by SHA-256.

The consumer checked a pinned byte vector, repeat encoding from independently constructed values, root and nested mixed-role order, and a removed subtree. At the same pointer it retained the original string `"+007"` and the later integer `7` under their respective source hashes. It also round-tripped duplicate records sharing one schema and pointer, escaped keys, nested typed extras and nulls. Tests rejected unknown schemas, invalid magic, truncation, trailing data, bad field names, duplicate fields, missing required data, invalid collection lengths, bad pointer syntax, an unsupported value tag and noncanonical string bytes. Rejected input remained byte-identical.

The full candidate suite passed 34 of 37. Its three failures match the historical baseline cases listed above. Remaining boundaries are the supported graph field types, explicit envelope limits, and compatibility with legacy Model serialization. The manifest hash identifies a schema. Authentication and payload integrity belong to the consuming transport.
