package net.wti.gradle.settings.plugin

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
}
