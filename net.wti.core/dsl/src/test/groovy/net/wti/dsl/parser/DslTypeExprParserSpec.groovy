package net.wti.dsl.parser

import net.wti.dsl.schema.DslSchema
import net.wti.dsl.schema.DslSchemaCompiler
import net.wti.dsl.type.DslTypeBoolean
import net.wti.dsl.type.DslTypeInteger
import net.wti.dsl.type.DslTypeMany
import net.wti.dsl.type.DslTypeMap
import net.wti.dsl.type.DslTypeName
import net.wti.dsl.type.DslTypeNamePair
import net.wti.dsl.type.DslTypeOne
import net.wti.dsl.type.DslTypeQualifiedName
import net.wti.dsl.type.DslTypeRef
import net.wti.dsl.type.DslTypeString
import net.wti.lang.parser.JavaParser
import net.wti.lang.parser.ast.expr.Expression
import net.wti.lang.parser.ast.expr.MethodCallExpr
import net.wti.lang.parser.ast.expr.UiContainerExpr
import spock.lang.Specification

///
/// DslTypeExprParserSpec:
///
/// Exercises parsing of type expressions from real xapi-dsl resource files,
/// so tests stay aligned with the DSL authoring surface syntax.
///
final class DslTypeExprParserSpec extends Specification {

    def "parse primitive type tags"() {
        given:
        final UiContainerExpr stringExpr = new UiContainerExpr("string")
        final UiContainerExpr nameExpr = new UiContainerExpr("name")
        final UiContainerExpr qualifiedNameExpr = new UiContainerExpr("qualifiedName")
        final UiContainerExpr boolExpr = new UiContainerExpr("bool")
        final UiContainerExpr intExpr = new UiContainerExpr("int")
        final UiContainerExpr namePairExpr = new UiContainerExpr("namePair")

        expect:
        DslTypeExprParser.parse(stringExpr) instanceof DslTypeString
        DslTypeExprParser.parse(nameExpr) instanceof DslTypeName
        DslTypeExprParser.parse(qualifiedNameExpr) instanceof DslTypeQualifiedName
        DslTypeExprParser.parse(boolExpr) instanceof DslTypeBoolean
        DslTypeExprParser.parse(intExpr) instanceof DslTypeInteger
        DslTypeExprParser.parse(namePairExpr) instanceof DslTypeNamePair
    }

    def "the child props map in test-dsl has string keys and string values"() {
        given:
        final DslModel model = new DslParser().parseResource("META-INF/xapi/test-dsl.xapi")

        when:
        final DslSchema schema = new DslSchemaCompiler().compile(model)
        final DslTypeMap props = schema.getElement("child").getAttribute("props").getType()

        then:
        props.getKeyType() instanceof DslTypeString
        props.getValueChoices()*.class == [DslTypeString]
    }

    def "typeRef preserves the declared alias"() {
        given:
        final UiContainerExpr expr = JavaParser.parseXapi(new StringReader('<typeRef name="Label" />'), true)

        when:
        final DslTypeRef ref = DslTypeExprParser.parse(expr)

        then:
        ref.getAliasName() == "Label"
    }

    def "parse one/many/map from call syntax"() {
        given:
        final UiContainerExpr stringExpr = new UiContainerExpr("string")
        final UiContainerExpr nameExpr = new UiContainerExpr("name")
        final UiContainerExpr boolExpr = new UiContainerExpr("bool")

        when:
        final MethodCallExpr oneCall =
                new MethodCallExpr(null, "one", Arrays.<Expression>asList(stringExpr, nameExpr))
        final MethodCallExpr manyCall =
                new MethodCallExpr(null, "many", Collections.<Expression>singletonList(stringExpr))
        final MethodCallExpr mapCall =
                new MethodCallExpr(null, "map", Arrays.<Expression>asList(boolExpr, stringExpr, nameExpr))

        then:
        final DslTypeOne one = (DslTypeOne) DslTypeExprParser.parse(oneCall)
        one.getChoices()*.class == [DslTypeString, DslTypeName]

        and:
        final DslTypeMany many = (DslTypeMany) DslTypeExprParser.parse(manyCall)
        many.getItemChoices()*.class == [DslTypeString]

        and:
        final DslTypeMap map = (DslTypeMap) DslTypeExprParser.parse(mapCall)
        map.getKeyType() instanceof DslTypeBoolean
        map.getValueChoices()*.class == [DslTypeString, DslTypeName]
    }
}
