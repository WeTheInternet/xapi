package net.wti.gradle.settings.plugin

import groovy.json.JsonSlurper
import org.gradle.testkit.runner.GradleRunner
import spock.lang.Specification
import spock.lang.TempDir

import java.util.jar.JarFile

class BridgeLivenessTest extends Specification {
    @TempDir File root

    def setup() {
        write('settings.gradle', """
plugins { id 'xapi-settings' }
rootProject.name = 'example'
""")
        write('schema.xapi', '''
<xapi-schema name="example" group="example" version="1"
    platforms=[main] modules=[main] projects={multiplatform:[lib]} />
''')
    }

    def "a reachable bridge keeps its coordinate and scopes without producing classes"() {
        given:
        schema('''
            <main published=true requires={ @transitive internal: "main:bridge" } />,
            <bridge published=true requires={
                @transitive internal: "main:leaf",
                @transitive(runtime_only) internal: "main:driver",
                @transitive(test) internal: "main:tools" } />,
            <leaf published=true />, <driver published=true />, <tools published=true />,
            <empty published=true />
        ''')
        source('main', 'Root')
        source('leaf', 'Leaf')
        source('driver', 'Driver')
        source('tools', 'Tools')

        when:
        publish(':lib-main:xapiPublish', ':lib-bridge:xapiPublish',
            ':lib-leaf:xapiPublish', ':lib-driver:xapiPublish')

        then:
        index('empty/publish').text == 'true'
        index('empty/live').text == '0'
        !script('empty').exists()
        !new File(root, 'build/xindex/coord/example/lib-empty').exists()

        and:
        index('leaf/live').text == '2'
        index('bridge/live').text == '1'
        !index('bridge/sources').exists()
        index('leaf/sources').isFile()
        index('bridge/publish').text == 'true'
        index('bridge/out/_lib/main/link').isFile()
        index('bridge/in/_lib/leaf/link').isFile()
        new File(root, 'build/xindex/coord/example/lib-bridge/1/internal/leaf').isFile()

        and:
        script('main').text.contains('api project(path: ":lib-bridge")')
        script('bridge').text.contains('api project(path: ":lib-leaf")')
        script('bridge').text.contains('runtimeOnly project(path: ":lib-driver")')
        script('bridge').text.contains('testImplementation project(path: ":lib-tools")')
        scopes('lib') == ['lib-bridge': 'compile']
        scopes('lib-bridge') == ['lib-leaf': 'compile', 'lib-driver': 'runtime']
        def variants = new JsonSlurper().parse(artifact('lib-bridge', 'module')).variants
        variants.find { it.name == 'apiElements' }.dependencies*.module == ['lib-leaf']
        variants.find { it.name == 'runtimeElements' }.dependencies*.module.sort() == ['lib-driver', 'lib-leaf']
        !entries(artifact('lib-bridge', 'jar')).any { it.endsWith('.class') }

        when: 'a fresh build consumes only the fixture POMs'
        write('consumer/src/main/java/Client.java', '''
public class Client {
    public static void main(String[] args) throws Exception {
        new Root();
        new Leaf();
        Class.forName("Driver");
    }
}
''')
        consume('''
plugins { id 'application' }
application { mainClass = 'Client' }
dependencies { implementation 'example:lib:1' }
tasks.named('compileJava') {
    doFirst { assert classpath.files*.name.sort() == ['lib-1.jar', 'lib-bridge-1.jar', 'lib-leaf-1.jar'] }
}
''', 'installDist')

        then:
        File[] jars = new File(root, 'consumer/build/install/consumer/lib').listFiles()
        jars*.name.sort() == ['consumer.jar', 'lib-1.jar', 'lib-bridge-1.jar', 'lib-driver-1.jar', 'lib-leaf-1.jar']
        jars.findAll { entries(it).contains('Leaf.class') }*.name == ['lib-leaf-1.jar']
        def urls = jars.collect { it.toURI().toURL() } as URL[]
        new URLClassLoader(urls, (ClassLoader) null).withCloseable { loader ->
            loader.loadClass('Client').main(new String[0])
            loader.getResource('Tools.class')
        } == null
    }

    def "two arms through source-less modules retain their shared dependency"() {
        given:
        schema('''
            <main published=true requires={ @transitive internal: ["main:left", "main:right"] } />,
            <left published=true requires={ @transitive internal: "main:shared" } />,
            <right published=true requires={ @transitive internal: "main:shared" } />,
            <shared published=true requires={ @transitive internal: "main:leaf" } />,
            <leaf published=true />
        ''')
        source('main', 'Root')
        source('leaf', 'Leaf')

        when:
        generate(':help')

        then:
        ['left', 'right'].each { arm ->
            assert script('main').text.contains("api project(path: \":lib-$arm\")")
            assert script(arm).text.contains('api project(path: ":lib-shared")')
        }
        script('shared').text.contains('api project(path: ":lib-leaf")')
    }

    def "cycle terminates with leaf=#leaf and consumer=#consumer"() {
        given:
        schema("""
            <main published=true ${consumer ? 'requires={ @transitive internal: "main:left" }' : ''} />,
            <left published=true requires={ @transitive internal: "main:right" } />,
            <right published=true requires={ @transitive internal: ["main:left", "main:leaf"] } />,
            <leaf published=true />
        """)
        if (consumer) {
            source('main', 'Root')
        }
        if (leaf) {
            source('leaf', 'Leaf')
        }

        when:
        generate(':help')

        then:
        index('left/live').text == (leaf ? '1' : '0')
        index('right/live').text == (leaf ? '1' : '0')
        script('left').isFile() == (consumer && leaf)
        script('right').isFile() == (consumer && leaf)

        where:
        leaf  | consumer
        false | false
        false | true
        true  | false
        true  | true
    }

    def "a platform bridge forwards inherited sources independently of binaries"() {
        given:
        write('lib/lib.xapi', '''
<xapi-schema inherit=false multiplatform=true
    platforms=[ <main published=true />,
        <gwt published=true replace="main" modules=[
            <main requires={ @transitive internal: "gwt:port" } />
        ] />
    ] modules=[ <main published=true />, <port published=true /> ] />
''')
        source('gwt', 'Client')
        source('port', 'Port')

        when:
        publish(':lib-gwt-sources:publishXapiPublicationToXapiLocalRepository',
            ':lib-gwtPort-sources:publishXapiPublicationToXapiLocalRepository',
            ':lib-port-sources:publishXapiPublicationToXapiLocalRepository')

        then:
        !index('gwtPort/sources').exists()
        index('gwtPort/in/_lib/port/link').isFile()
        !index('gwtPort/in/_lib/gwtPort/link').exists()
        script('gwtPort').text.contains('api project(path: ":lib-port")')
        script('gwt').text.contains('api project(path: ":lib-gwtPort")')
        !script('gwtPort').text.contains('api project(path: ":lib-gwtPort")')
        scopes('lib-gwt-sources') == ['lib-port-gwt-sources': 'compile']
        scopes('lib-port-gwt-sources') == ['lib-port-sources': 'compile']
        !artifact('lib-port-gwt', 'jar').exists()

        when: 'source siblings resolve transitively without publishing binaries'
        consume('''
configurations { rawSources }
dependencies { rawSources 'example:lib-gwt-sources:1' }
tasks.register('collectSources', Sync) {
    from configurations.rawSources
    into 'build/sources'
}
''', 'collectSources')

        then:
        File[] jars = new File(root, 'consumer/build/sources').listFiles()
        jars*.name.sort() == ['lib-gwt-sources-1.jar', 'lib-port-gwt-sources-1.jar', 'lib-port-sources-1.jar']
        jars.findAll { entries(it).contains('Port.java') }*.name == ['lib-port-sources-1.jar']
    }

    def "a source-less project dependency is an explicit entry point"() {
        given:
        write('schema.xapi', '''
<xapi-schema name="example" group="example" version="1"
    platforms=[main] modules=[main] projects={multiplatform:[lib, entry]} />
''')
        write('entry/entry.xapi', '''
<xapi-schema inherit=false multiplatform=true platforms=[ <main published=true /> ]
    modules=[ <main published=true requires={ @transitive project: ":lib" } /> ] />
''')
        schema('<main published=true />')
        source('main', 'Root')

        when:
        publish(':entry-main:xapiPublish', ':lib-main:xapiPublish')

        then:
        new File(root, 'build/xindex/path/_entry/main/live').text == '4'
        !new File(root, 'build/xindex/path/_entry/main/sources').exists()
        scopes('entry') == [lib: 'compile']

        when:
        write('consumer/src/main/java/Client.java', 'class Client { Root root; }')
        consume("plugins { id 'java' }\ndependencies { implementation 'example:entry:1' }", 'compileJava')

        then:
        new File(root, 'consumer/build/classes/java/main/Client.class').isFile()
    }

    private File artifact(String name, String type) {
        new File(root, "repo/example/$name/1/$name-1.$type")
    }

    private Map scopes(String name) {
        def pom = new XmlSlurper().parse(artifact(name, 'pom'))
        assert pom.artifactId.text() == name
        pom.dependencies.dependency.collectEntries { dep -> [(dep.artifactId.text()): dep.scope.text()] }
    }

    private static List<String> entries(File jar) {
        new JarFile(jar).withCloseable { it.entries().toList()*.name }
    }

    private void consume(String build, String task) {
        write('consumer/settings.gradle', '''
rootProject.name = 'consumer'
dependencyResolutionManagement {
    repositories {
        maven {
            url = uri('../repo')
            metadataSources {
                mavenPom()
                ignoreGradleMetadataRedirection()
            }
        }
    }
}
''')
        write('consumer/build.gradle', build)
        GradleRunner.create().withProjectDir(new File(root, 'consumer'))
            .withArguments('--offline', '--max-workers=1', task).build()
    }

    private void schema(String modules) {
        write('lib/lib.xapi', """
<xapi-schema inherit=false multiplatform=true
    platforms=[ <main published=true /> ] modules=[$modules] />
""")
    }

    private void source(String key, String name) {
        write("lib/src/$key/java/${name}.java", "public class $name {}")
    }

    private void write(String path, String content) {
        File file = new File(root, path)
        file.parentFile.mkdirs()
        file.text = content
    }

    private File index(String path) {
        new File(root, "build/xindex/path/_lib/$path")
    }

    private File script(String key) {
        new File(root, "lib/src/$key/lib${key.capitalize()}.gradle")
    }

    private void publish(String... tasks) {
        generate('-x', 'javadoc', *tasks)
    }

    private void generate(String... tasks) {
        GradleRunner.create().withProjectDir(root).withPluginClasspath()
            .withArguments(['--offline', '--max-workers=1'] + tasks.toList())
            .build()
    }
}
