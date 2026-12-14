package net.wti.gradle.settings.plugin

import groovy.xml.XmlSlurper
import org.gradle.testkit.runner.GradleRunner
import spock.lang.Specification
import spock.lang.TempDir

class InternalDeclarationTest extends Specification {
    @TempDir File root

    void put(String path, String contents) {
        File file = new File(root, path)
        file.parentFile.mkdirs()
        file.text = contents
    }

    void setup() {
        put('settings.gradle', "plugins { id 'xapi-settings' }\nrootProject.name = 'sampleBuild'\n")
        put('schema.xapi', '''<xapi-schema name="sampleBuild" group="example" version="1"
            platforms=[main] modules=[main] projects={multiplatform:[lib]} />''')
    }

    GradleRunner runner(String... tasks) {
        GradleRunner.create().withProjectDir(root).withPluginClasspath()
            .withArguments(['--offline', '--max-workers=1'] + tasks.toList())
    }

    void assertEdge(String from, String into, String decoy) {
        File index = new File(root, 'build/xindex/path/_lib')
        assert new File(index, "$from/in/_lib/$into/link").text == "_lib/$into"
        assert new File(index, "$into/out/_lib/$from/link").text == "_lib/$from"
        assert !new File(index, "$from/in/_lib/$decoy").exists()
        assert !new File(index, "$decoy/out/_lib/$from").exists()
        String script = new File(root, "lib/src/$from/lib${from.capitalize()}.gradle").text
        assert script.count("api project(path: \":lib-$into\")") == 1
        assert !script.contains("\":lib-$decoy\"")
    }

    def "GWT binds bare and explicitly qualified targets before emitting metadata"() {
        given:
        put('lib/lib.xapi', '''<xapi-schema inherit=false multiplatform=true
            platforms=[<main published=true publishSource=true />, <gwt published=true modules=[
                <main requires={ @transitive internal: "testTools" } />,
                <original requires={ @transitive internal: "main:testTools" } />,
                <both requires={ @transitive internal: ["testTools", "gwt:testTools"] } />
            ] />]
            modules=[<main published=true />, <testTools published=true />] />''')
        put('lib/src/testTools/java/MainTools.java', 'public class MainTools {}')
        put('lib/src/gwtTestTools/java/GwtTools.java', 'public class GwtTools {}')
        put('lib/src/gwt/java/App.java', 'class App { GwtTools tools; }')
        put('lib/src/gwtOriginal/java/Original.java', 'class Original { MainTools tools; }')
        put('lib/src/gwtBoth/java/Both.java', 'class Both { GwtTools tools; }')

        when:
        runner(':lib-gwt:compileJava', ':lib-gwtOriginal:compileJava', ':lib-gwtBoth:compileJava',
            ':lib-gwt:generatePomFileForXapiPublication', ':lib-gwtOriginal:generatePomFileForXapiPublication').build()

        then:
        assertEdge('gwt', 'gwtTestTools', 'testTools')
        assertEdge('gwtBoth', 'gwtTestTools', 'testTools')
        assertEdge('gwtOriginal', 'testTools', 'gwtTestTools')
        String gwt = new File(root, 'lib/src/gwt/build/publications/xapi/pom-default.xml').text
        String original = new File(root, 'lib/src/gwtOriginal/build/publications/xapi/pom-default.xml').text
        gwt.contains('<artifactId>lib-testTools-gwt</artifactId>')
        !gwt.contains('<artifactId>lib-testTools</artifactId>')
        original.contains('<artifactId>lib-testTools</artifactId>')
        !original.contains('<artifactId>lib-testTools-gwt</artifactId>')
    }

    def "a replayed platform requirement retains its declaring platform"() {
        given:
        // Only main is inherited when platform requirements are applied.
        // The child adds the target and decoys, avoiding an implicit probe self-edge.
        put('schema.xapi', '''<xapi-schema name="sampleBuild" group="example" version="1"
            platforms=[main,
                <impl replace="main" requires={ @transitive internal: "probe" } />,
                <sample replace="impl" requires={ @transitive internal: "main:other" } />]
            modules=[main]
            projects=[<lib multiplatform=true platforms=[main,impl,sample] modules=[main,probe,other] />] />''')
        ['main', 'probe', 'other', 'impl', 'implProbe', 'sampleProbe'].each { part ->
            put("lib/src/$part/java/Fixture.java", "class ${part.capitalize()}Fixture {}")
        }
        put('lib/src/sample/java/Leaf.java', 'class Leaf { ImplProbeFixture probe; }')

        when:
        runner(':lib-sample:compileJava').build()

        then:
        assertEdge('impl', 'implProbe', 'probe')
        assertEdge('sample', 'implProbe', 'sampleProbe')
        !new File(root, 'build/xindex/path/_lib/sample/in/_lib/probe').exists()
    }

    def "a synthetic include does not become a second dependency on the same project"() {
        given:
        put('lib/lib.xapi', '''<xapi-schema inherit=false multiplatform=true
            platforms=[impl] modules=[<main include=[bridge] />, bridge] />''')
        put('lib/src/impl/java/Client.java', 'class Client { Bridge bridge; }')
        put('lib/src/implBridge/java/Bridge.java', 'public class Bridge {}')

        when:
        runner(':lib-impl:compileJava').build()

        then:
        String script = new File(root, 'lib/src/impl/libImpl.gradle').text
        script.count('project(path: ":lib-implBridge")') == 1
    }

    def "a bare name takes the default platform even when the default module is different"() {
        given:
        put('lib/lib.xapi', '''<xapi-schema inherit=false multiplatform=true
            platforms=[<main modules=[<main requires={ @transitive internal: "probe" } />] />,aux]
            modules=[main,probe] />''')
        put('lib/src/main/java/App.java', 'class App { Expected value; }')
        put('lib/src/probe/java/Expected.java', 'public class Expected {}')
        put('lib/src/auxProbe/java/Decoy.java', 'public class Decoy {}')
        new File(root, 'settings.gradle') << '''
def pm = net.wti.gradle.settings.api.PlatformModule
assert pm.parse("probe").toStringStrict() == "main:probe"
assert pm.parse("probe") == pm.parse("main:main").edit("probe")
'''

        when:
        runner('-Dxapi.default.platform=main', '-Dxapi.default.module=aux', ':lib-main:compileJava')
            .withTestKitDir(new File(root, 'isolated-testkit')).build()

        then:
        assertEdge('main', 'probe', 'auxProbe')
        new File(root, 'build/xindex/coord/example/lib/1/internal/probe').file
    }

    def "blanket #form requirements keep the declaring platform with inherited probe=#inheritedProbe"() {
        given:
        // Include a distinct requirement on sample to trigger replay of the impl declaration.
        String inherited = inheritedProbe ? 'main,probe' : 'main'
        put('schema.xapi', """<xapi-schema name="sampleBuild" group="example" version="1"
            platforms=[<main published=true />,
                <impl published=true replace="main" requires=$form />,
                <sample published=true needSource=true replace="impl" requires={ @transitive internal: "main:other" } />]
            modules=[$inherited]
            projects=[<lib multiplatform=true platforms=[main,impl,sample]
                modules=[<main published=true />, <probe published=true />, <other published=true />] />] />""")
        ['main','probe','other','impl','sampleProbe'].each { key ->
            put("lib/src/$key/java/Fixture.java", "class ${key.capitalize()}Fixture {}")
        }
        put('lib/src/implProbe/java/Owned.java', 'public class Owned {}')
        put('lib/src/sample/java/Client.java', 'class Client { Owned value; }')

        when:
        runner(':lib-sample:compileJava', ':lib-sample:generatePomFileForXapiPublication',
            ':lib-sample-sources:generatePomFileForXapiPublication').build()

        then:
        File index = new File(root, 'build/xindex/path/_lib')
        !new File(index, 'implProbe/in/_lib/implProbe').exists()
        !new File(index, 'implProbe/out/_lib/implProbe').exists()
        new File(index, 'impl/in/_lib/implProbe/link').text == '_lib/implProbe'
        new File(index, 'sample/in/_lib/implProbe/link').text == '_lib/implProbe'
        new File(index, 'implProbe/out/_lib/sample/link').text == '_lib/sample'
        !new File(index, 'sample/in/_lib/sampleProbe').exists()
        !new File(index, 'sample/in/_lib/probe').exists()
        // The replacement and the replayed requirement have different scopes.
        // A same-named module on another platform is still a valid provider.
        String probe = new File(root, 'lib/src/sampleProbe/libSampleProbe.gradle').text
        probe.contains('api project(path: ":lib-implProbe")')
        probe.contains('implementation project(path: ":lib-implProbe")') == inheritedProbe
        File src = new File(root, 'lib/src/sample')
        String script = new File(src, 'libSample.gradle').text
        script.count('implementation project(path: ":lib-implProbe")') == 1
        !script.contains('":lib-sampleProbe"')
        String raw = new File(src, 'build/srcModSample/libSample-sources.gradle').text
        raw.count('api project(path: ":lib-implProbe-sources")') == 1
        !raw.contains('":lib-sampleProbe-sources"')
        assertProbePom(src, 'lib-probe-impl', 'runtime')
        assertProbePom(new File(src, 'build/srcModSample'), 'lib-probe-impl-sources', 'compile')

        where:
        form                           | inheritedProbe
        '{ internal: "probe" }'         | true
        '["probe"]'                     | false
        '["probe"]'                     | true
        '{ internal: { impl: probe } }' | true
    }

    void assertProbePom(File project, String expected, String scope) {
        def pom = new XmlSlurper().parse(new File(project, 'build/publications/xapi/pom-default.xml'))
        def probes = pom.dependencies.dependency.findAll { it.artifactId.text().startsWith('lib-probe') }
        assert probes.collect { [it.artifactId.text(), it.scope.text()] } == [[expected, scope]]
    }

    def "explicit module requirement on #target still exposes a cycle"() {
        given:
        put('lib/lib.xapi', """<xapi-schema inherit=false multiplatform=true
            platforms=[main, <impl modules=[
                <main requires={ internal: "$target" } />,
                <probe requires={ internal: "main" } />
            ] />] modules=[main,probe] />""")
        put('lib/src/impl/java/Client.java', 'class Client {}')
        put('lib/src/implProbe/java/Probe.java', 'class Probe {}')

        when:
        def result = runner(':lib-impl:compileJava').buildAndFail()

        then:
        result.output.contains('Circular dependency') || result.output.contains('Cannot include yourself') ||
            result.output.contains('Illegal XApi dependency cycle')

        where:
        target << ['main', 'probe']
    }

    def "sample uses the closest predecessor when parent=#parentAlias and child=#childAlias"() {
        given:
        String parent = parentAlias ? """, <impl published=true ${parentAlias}="main" />""" : ''
        String child = childAlias ? """<impl published=true ${childAlias}="$base" />""" : 'impl'
        // Only main is inherited while requirements are replayed. The child adds the probe modules.
        put('schema.xapi', """<xapi-schema name="sampleBuild" group="example" version="1"
            platforms=[<main published=true publishSource=true requires={ @transitive internal: "probe" } />,
                <alt published=true publishSource=true requires={ @transitive internal: "probe" } />$parent]
            modules=[main] projects=[<lib multiplatform=true
                platforms=[main,alt,$child,
                    <sample published=true needSource=true replace="impl"
                        requires={ @transitive internal: "main:other" } />]
                modules=[<main published=true />, <probe published=true />, <other published=true />] />] />""")
        ['main','alt','impl','other','probe','altProbe','implProbe','sampleProbe'].each { key ->
            put("lib/src/$key/java/Fixture.java", "class ${key.capitalize()}Fixture {}")
        }
        String sentinel = probe.capitalize() + 'Fixture'
        put('lib/src/sample/java/Leaf.java', "class Leaf { ImplFixture middle; $sentinel required; }")

        when:
        runner(':lib-sample:compileJava', ':lib-sample:generatePomFileForXapiPublication',
            ':lib-sample-sources:generatePomFileForXapiPublication').build()

        then:
        // Compilation may succeed through impl even when the direct sample requirement was lost.
        assertEdge('sample', probe, probe == 'probe' ? 'altProbe' : 'probe')
        assertEdge('sample', 'impl', 'sampleProbe')
        assertEdge('impl', base, base == 'main' ? 'alt' : 'main')
        !new File(root, 'build/xindex/path/_lib/sample/in/_lib/implProbe').exists()
        File src = new File(root, 'lib/src/sample')
        File raw = new File(src, 'build/srcModSample')
        new File(raw, 'libSample-sources.gradle').text.count("api project(path: \":lib-${probe}-sources\")") == 1
        assertProbePom(src, artifact, 'compile')
        assertProbePom(raw, artifact + '-sources', 'compile')

        when:
        // Keep the module and source root intact, and remove only the expected class.
        put("lib/src/$probe/java/Fixture.java", 'class RenamedFixture {}')
        def result = runner(':lib-sample:compileJava').buildAndFail()

        then:
        result.output.contains('cannot find symbol')
        result.output.contains(sentinel)

        where:
        parentAlias | childAlias | base   | probe      | artifact
        null        | 'replace'  | 'main' | 'probe'    | 'lib-probe'
        null        | 'replaces' | 'main' | 'probe'    | 'lib-probe'
        'replace'   | null       | 'main' | 'probe'    | 'lib-probe'
        'replaces'  | null       | 'main' | 'probe'    | 'lib-probe'
        'replace'   | 'replaces' | 'alt'  | 'altProbe' | 'lib-probe-alt'
        'replaces'  | 'replace'  | 'alt'  | 'altProbe' | 'lib-probe-alt'
    }
}
