package net.wti.dsl.parser

import spock.lang.Specification
import spock.lang.TempDir

import javax.tools.ToolProvider
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

final class DslGraphEmitterContractSpec extends Specification {
    private static final String FIXTURE = 'net/wti/dsl/emitter-contract/'

    @TempDir
    Path scratch

    def "two schemas emit deterministic Java 8 sources consumed as immutable typed data"() {
        given:
        final Path first = Files.createDirectory(scratch.resolve('first'))
        final Path second = Files.createDirectory(scratch.resolve('second'))
        final Path classes = Files.createDirectory(scratch.resolve('classes'))

        when:
        generate(first)
        generate(second)
        final List<String> paths = javaPaths(first)
        final Path consumer = scratch.resolve('ContractConsumer.java')
        Files.write(consumer, CONSUMER.getBytes(StandardCharsets.UTF_8))

        then:
        paths == javaPaths(second)
        paths == [
            'net/wti/fixture/measurement/graph/MeterSampleEl.java',
            'net/wti/fixture/measurement/graph/MeterSampleElBuilder.java',
            'net/wti/fixture/projectconfig/graph/ProjectConfigEl.java',
            'net/wti/fixture/projectconfig/graph/ProjectConfigElBuilder.java'
        ]
        paths.every { String name -> Arrays.equals(Files.readAllBytes(first.resolve(name)),
                                                    Files.readAllBytes(second.resolve(name))) }

        when:
        final compiler = ToolProvider.systemJavaCompiler
        assert compiler != null : 'A JDK with javac must run this integration spec'
        final List<String> args = System.getProperty('java.specification.version') == '1.8'
            ? ['-source', '8', '-target', '8'] : ['--release', '8']
        args.addAll(['-proc:none', '-d', classes.toString(), consumer.toString()])
        args.addAll(paths.collect { String name -> first.resolve(name).toString() })
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream()
        final int compiled = compiler.run(null, null, diagnostics, args as String[])

        then:
        compiled == 0 || throwCompileFailure(diagnostics)

        when:
        new URLClassLoader([classes.toUri().toURL()] as URL[], ClassLoader.systemClassLoader).withCloseable { URLClassLoader loader ->
            loader.loadClass('ContractConsumer').getMethod('verify').invoke(null)
        }

        then:
        noExceptionThrown()
    }

    def "unsupported declarations leave no partial output"() {
        given:
        final Path output = scratch.resolve('unsupported')
        final DslModel model = new DslParser().parseResource('META-INF/xapi/simple-dsl.xapi')

        when:
        new DslGraphGenerator().generate(model, output)

        then:
        thrown(IllegalArgumentException)
        !Files.exists(output)
    }

    private static boolean throwCompileFailure(final ByteArrayOutputStream diagnostics) {
        throw new AssertionError((Object) diagnostics.toString('UTF-8'))
    }

    private static void generate(final Path output) {
        final DslParser parser = new DslParser()
        final DslGraphGenerator emitter = new DslGraphGenerator()
        for (final String name : ['project-config-schema.xapi', 'meter-schema.xapi']) {
            emitter.generate(parser.parseResource(FIXTURE + name), output)
        }
    }

    private static List<String> javaPaths(final Path root) {
        Files.walk(root).withCloseable { stream ->
            stream.filter { Path path -> path.toString().endsWith('.java') }
                .map { Path path -> root.relativize(path).toString().replace(File.separator, '/') }
                .sorted().iterator().toList()
        }
    }

    private static final String CONSUMER = '''
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.wti.fixture.measurement.graph.MeterSampleEl;
import net.wti.fixture.measurement.graph.MeterSampleElBuilder;
import net.wti.fixture.projectconfig.graph.ProjectConfigEl;
import net.wti.fixture.projectconfig.graph.ProjectConfigElBuilder;

public class ContractConsumer {
    public static void verify() {
        List<String> ids = new ArrayList<>(Arrays.asList("category-documentation", "category-development"));
        ProjectConfigElBuilder builder = new ProjectConfigElBuilder().setProjectId("project-contract")
            .setCategoryRefs(ids).setMarker("throw new IllegalStateException();");
        ProjectConfigEl before = builder.build();
        ids.clear();
        builder.setProjectId("second").setCategoryRefs(Arrays.asList("category-test"));
        require(before.getProjectId().equals("project-contract"), "builder reused snapshot state");
        require(before.getCategoryRefs().equals(Arrays.asList("category-documentation", "category-development")),
            "lost order, resolved IDs, or aliased caller list");
        require(before.getLabel() == null, "absent optional label was populated");
        require(before.getMarker().equals("throw new IllegalStateException();"), "marker was not inert text");
        try {
            before.getCategoryRefs().clear();
            throw new AssertionError("snapshot list writable");
        } catch (UnsupportedOperationException expected) {
            // Immutable public state.
        }
        MeterSampleEl sample = new MeterSampleElBuilder().setSampleId("sample-1").setReading(Integer.valueOf(7)).build();
        require(Integer.valueOf(7).equals(sample.getReading()), "wrong scalar");
        require(Boolean.FALSE.equals(sample.getVerified()), "literal default omitted");
        String escaped = "alpha" + (char) 13 + (char) 10 + (char) 34 + (char) 92 + ";";
        require(escaped.equals(sample.getBanner()), "escaped string default was changed");
        try {
            new MeterSampleElBuilder().setSampleId("sample-1").build();
            throw new AssertionError("missing required value accepted");
        } catch (IllegalArgumentException | IllegalStateException expected) {
            // Required validation is on build.
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
'''
}
