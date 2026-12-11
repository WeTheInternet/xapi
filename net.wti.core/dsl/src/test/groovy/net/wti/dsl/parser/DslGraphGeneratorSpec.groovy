package net.wti.dsl.parser

import net.wti.dsl.graph.GraphValue
import net.wti.dsl.schema.GraphManifest
import spock.lang.Specification
import spock.lang.TempDir
import javax.tools.ToolProvider
import java.nio.file.Files

class DslGraphGeneratorSpec extends Specification {
    @TempDir File temp

    private File fixture(String name) { new File(getClass().getResource("/graph/" + name).toURI()) }

    private File generate(File schema, String dir) {
        def output = new File(temp, dir)
        DslGraphGenerator.main([schema.path, output.path] as String[])
        new File(output, 'example/catalog/SampleCatalogGraphFactory.java')
    }

    def "public CLI generates Java that a typed consumer compiles and runs"() {
        given:
        def source = generate(fixture('current.xapi'), 'src')
        def classDir = new File(temp, 'classes')
        classDir.mkdir()
        def runtime = new File(GraphValue.protectionDomain.codeSource.location.toURI())
        def compiler = ToolProvider.systemJavaCompiler

        expect:
        compiler.run(null, null, null, '-source', '8', '-target', '8', '-classpath', runtime.path,
                '-d', classDir.path, source.path, fixture('CatalogConsumer.java').path, fixture('MigrationConsumer.java').path) == 0

        when:
        new URLClassLoader([classDir.toURI().toURL()] as URL[], getClass().classLoader).withCloseable { loader ->
            loader.loadClass('example.consumer.CatalogConsumer').getMethod('main', String[].class)
                    .invoke(null, [new String[0]] as Object[])
            loader.loadClass('example.consumer.MigrationConsumer').getMethod('main', String[].class)
                    .invoke(null, [[fixture('previous.manifest').path] as String[]] as Object[])
        }
        then:
        noExceptionThrown()
    }

    def "generated factories round trip ordered wire edges and retained extras through two migrations"() {
        given:
        def generated = new File(temp, 'wire-src')
        ['source-catalog', 'counted-catalog', 'flagged-catalog'].each { name ->
            DslGraphGenerator.main([fixture('wire/' + name + '.xapi').path, generated.path] as String[])
        }
        def classes = new File(temp, 'wire-classes')
        classes.mkdir()
        def runtime = new File(GraphValue.protectionDomain.codeSource.location.toURI())
        def args = ['-source', '8', '-target', '8', '-classpath', runtime.path, '-d', classes.path]
        args.addAll(new File(generated, 'example/wire').listFiles().findAll { it.name.endsWith('.java') }*.path)
        args << fixture('wire/WireConsumer.java').path

        expect:
        ToolProvider.systemJavaCompiler.run(null, null, null, args as String[]) == 0

        when:
        new URLClassLoader([classes.toURI().toURL()] as URL[], getClass().classLoader).withCloseable { loader ->
            loader.loadClass('example.consumer.WireConsumer').getMethod('main', String[].class)
                    .invoke(null, [new String[0]] as Object[])
        }

        then:
        noExceptionThrown()
    }

    def "unsupported types and Java getter collisions fail before publication"() {
        given:
        def schema = new File(temp, 'invalid.xapi')
        schema.text = fixture('current.xapi').text.replace('count: <integer />', field)
        def output = new File(temp, 'output')

        when:
        DslGraphGenerator.main([schema.path, output.path] as String[])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(reason)
        !output.exists()

        where:
        field                                   | reason
        'count: <json />'                       | 'Unsupported attribute type'
        'count: <integer />, count: <integer />' | 'Duplicate field'
        'count: <integer required=maybe />'   | 'Invalid required value'
        'label_count: <integer />, labelCount: <integer />' | 'Getter collision'
    }

    def "a single structural edit changes the content ID"() {
        given:
        def schema = fixture('current.xapi')
        def modified = new File(temp, 'modified.xapi')
        modified.text = schema.text.replace(original, replacement)
        def normal = generate(schema, 'original')
        def changed = generate(modified, 'changed')
        def id = { File java -> (java.text =~ /SCHEMA_ID = "([a-f0-9]{64})"/)[0][1] }

        expect:
        id(normal) != id(changed)

        where:
        original               | replacement
        'count: <integer />'    | 'count: <string />'
        'title: <string required=true />' | 'title: <string required=false />'
        'entry: <element-ref'   | 'part: <element-ref'
    }

    def "wire manifest is reproducible across generation and Java package changes"() {
        given:
        def old = generate(fixture('previous.xapi'), 'old')
        def current = generate(fixture('current.xapi'), 'current')
        def manifest = { File java ->
            def id = (java.text =~ /SCHEMA_ID = "([a-f0-9]{64})"/)[0][1]
            new File(java.parentFile, id + '.manifest').getText('UTF-8')
        }
        def reordered = new File(temp, 'reordered.xapi')
        reordered.text = fixture('current.xapi').text
                .replace('label: <string />, description: <string />', 'description: <string />, label: <string />')
                .replace('example.catalog', 'example.renamed')

        when:
        generate(reordered, 'again')

        then:
        manifest(old) == fixture('previous.manifest').getText('UTF-8')
        manifest(current) == fixture('current.manifest').getText('UTF-8')
        manifest(new File(temp, 'again/example/renamed/SampleCatalogGraphFactory.java')) == manifest(current)
        GraphManifest.parse(manifest(old)).id() != GraphManifest.parse(manifest(current)).id()
        current.text.contains(GraphManifest.parse(manifest(current)).id())
        Files.readAllBytes(current.toPath()) == Files.readAllBytes(generate(fixture('current.xapi'), 'repeat').toPath())
    }
}
