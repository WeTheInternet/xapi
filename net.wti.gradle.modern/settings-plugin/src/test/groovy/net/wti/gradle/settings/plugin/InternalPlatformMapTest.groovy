package net.wti.gradle.settings.plugin

import org.gradle.testkit.runner.GradleRunner
import spock.lang.Specification
import spock.lang.TempDir

class InternalPlatformMapTest extends Specification {
    @TempDir File root

    def "internal platform map and qualified string select the same module"() {
        given:
        new File(root, 'settings.gradle').text = """
plugins { id 'xapi-settings' }
rootProject.name = 'example'
"""
        new File(root, 'schema.xapi').text = '''
<xapi-schema name="example" group="example" version="1"
    platforms=[main] modules=[main] projects={multiplatform:[alpha, beta]} />
'''
        ['alpha', 'beta'].each { owner ->
            File projectDir = new File(root, owner)
            projectDir.mkdirs()
            new File(projectDir, owner + '.xapi').text = '''
<xapi-schema inherit=false multiplatform=true
    platforms=[ <main published=true />,
        <gwt published=true replace="main" modules=[
            <main requires={ @transitive(test) internal: { gwt: testTools } } />,
            <mapped requires={ @transitive internal: { gwt: testTools } } />,
            <both requires={ @transitive internal: "gwt:testTools",
                             @transitive internal: { gwt: testTools } } />
        ] />
    ]
    modules=[ <main published=true />, <testTools published=true /> ] />
'''
            ['main', 'testTools', 'gwt', 'gwtTestTools', 'gwtMapped', 'gwtBoth'].each { key ->
                File src = new File(projectDir, "src/$key/java")
                src.mkdirs()
                new File(src, 'Example.java').text = 'class Example {}'
            }
        }

        when:
        GradleRunner.create().withProjectDir(root).withPluginClasspath()
            .withArguments('--offline', '--max-workers=1', ':alpha-gwtMapped:generatePomFileForXapiPublication')
            .build()

        then:
        ['alpha', 'beta'].each { owner ->
            File index = new File(root, "build/xindex/path/_$owner")
            assert new File(index, "gwtMapped/in/_$owner/gwtTestTools/link").isFile()
            assert !new File(index, "gwtMapped/in/_$owner/gwt/link").exists()
            File src = new File(root, "$owner/src")
            String main = new File(src, "gwt/${owner}Gwt.gradle").text
            assert main.contains("testImplementation project(path: \":${owner}-gwtTestTools\")")
            assert !main.contains("testImplementation project(path: \":${owner}-gwt\")")
            String both = new File(src, "gwtBoth/${owner}GwtBoth.gradle").text
            assert both.count("api project(path: \":${owner}-gwtTestTools\")") == 1
            assert !both.contains("api project(path: \":${owner}-gwt\")")
        }
        String pom = new File(root, 'alpha/src/gwtMapped/build/publications/xapi/pom-default.xml').text
        pom.contains('<artifactId>alpha-testTools-gwt</artifactId>')
        !pom.contains('<artifactId>alpha-gwt</artifactId>')
    }
}
