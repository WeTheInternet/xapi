package net.wti.lang.parser

import spock.lang.Specification

import java.nio.charset.StandardCharsets

class XapiDocumentSpec extends Specification {

    private static InputStream input(String document) {
        new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8))
    }

    def "strict document parsing returns complete roots in order across comments"() {
        when:
        def roots = JavaParser.parseXapiDocument(input('<one/> /* middle */ <two/> // tail\n'), 'UTF-8')

        then:
        roots.collect { it.name } == ['one', 'two']
    }

    def "strict document parsing rejects EOF inside a later root"() {
        when:
        JavaParser.parseXapiDocument(input('<one/> <two'), 'UTF-8')

        then:
        thrown(ParseException)
    }

    def "tolerant parsing still returns the complete prefix"() {
        when:
        def roots = JavaParser.parseXapiMany(input('<one/> <two'), 'UTF-8', false)

        then:
        roots.collect { it.name } == ['one']
    }
}
