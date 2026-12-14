package net.wti.gradle.settings;

import net.wti.gradle.api.MinimalProjectView;
import net.wti.gradle.settings.api.*;
import net.wti.gradle.settings.index.IndexNode;
import net.wti.gradle.settings.index.IndexNodePool;
import net.wti.gradle.settings.index.LivenessReason;
import net.wti.gradle.settings.schema.DefaultSchemaMetadata;
import net.wti.gradle.tools.InternalGradleCache;
import net.wti.lang.parser.JavaParser;
import net.wti.lang.parser.ParseException;
import net.wti.lang.parser.ast.HasAnnotationExprs;
import net.wti.lang.parser.ast.expr.*;
import net.wti.lang.parser.ast.visitor.ComposableXapiVisitor;
import net.wti.lang.parser.ast.visitor.DumpVisitor;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import xapi.constants.X_Namespace;
import xapi.fu.*;
import xapi.fu.data.ListLike;
import xapi.fu.data.MapLike;
import xapi.fu.data.MultiList;
import xapi.fu.data.SetLike;
import xapi.fu.itr.*;
import xapi.fu.java.X_Jdk;
import xapi.fu.log.Log;
import xapi.fu.log.Log.LogLevel;
import xapi.gradle.fu.LazyString;
import xapi.string.X_String;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;

import static net.wti.gradle.settings.api.QualifiedModule.UNKNOWN_VALUE;
import static net.wti.gradle.tools.InternalGradleCache.buildOnce;
import static net.wti.lang.parser.ast.visitor.ComposableXapiVisitor.whenMissingFail;

/**
 * Converts schema.xapi files into {@link DefaultSchemaMetadata} classes.
 *
 * Not really a parser as much as it is a visitor of parsed xapi,
 * which fills in an instance of SchemaMetadata from said file.
 *
 * Created by James X. Nelson (James@WeTheInter.net) on 29/07/19 @ 5:09 AM.
 */
public interface XapiSchemaParser {

    String INTERNAL_DECLARATION = "xapi.internal.declaration";

    static XapiSchemaParser fromView(MinimalProjectView root) {
        return root::getRootProject;
    }

    MinimalProjectView getView();

    default IndexNodePool getNodePool() {
        return IndexNodePool.fromSettings(getView().getSettings());
    }

    default DefaultSchemaMetadata getSchema(final String explicitPlatform) {
        return buildOnce(getView().getRootProject(), DefaultSchemaMetadata.EXT_NAME, v->parseSchema(v, explicitPlatform));
    }

    /**
     * Find the schema.xapi file for a given project, and parse it.
     *
     * @param p                - A {@link MinimalProjectView}, to be able to look up properties and locate a project directory.
     * @param explicitPlatform - The value of property xapi.platform, if not null or empty, will limit the scope of realized platforms
     * @return A parsed {@link DefaultSchemaMetadata} file.
     */
    default DefaultSchemaMetadata parseSchema(MinimalProjectView p, final String explicitPlatform) {
        File schemaFile = getProperties().getRootSchemaFile(p);
        final DefaultSchemaMetadata metadata = new DefaultSchemaMetadata(null, schemaFile);
        if (schemaFile.exists()) {
            return parseSchemaFile(null, metadata, p.getProjectDir(), explicitPlatform);
        }
        return metadata;
    }

    /**
     * Parse a supplied "schema.xapi" file.
     *
     * @param parent           Optional parent of the target metadata.
     * @param metadata         A schema metadata instance for us to fill out.
     * @param relativeRoot     In case the schemaFile is relative, where to try resolving it.
     * @param explicitPlatform
     * @return A parsed {@link DefaultSchemaMetadata} file.
     * @return A parsed {@link DefaultSchemaMetadata} file.
     * <p>
     * We will throw illegal argument exceptions if you provide a non-existent absolute-path-to-a-schema-file.
     * Relative paths will be more forgiving.
     */
    default DefaultSchemaMetadata parseSchemaFile(
            DefaultSchemaMetadata parent,
            DefaultSchemaMetadata metadata,
            File relativeRoot,
            final String explicitPlatform) {
        File schemaFile = normalizeSchemaFile(relativeRoot, metadata.getSchemaFile());
        if (!schemaFile.exists()) {
            return new DefaultSchemaMetadata(parent, schemaFile);
        }
        final UiContainerExpr expr;
        try (
                FileInputStream fio = new FileInputStream(schemaFile)
        ) {
            expr = JavaParser.parseUiContainerMergeMany(schemaFile.getAbsolutePath(), fio, LogLevel.INFO);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to load file://" + schemaFile.getAbsolutePath(), e);
        } catch (ParseException e) {
            throw new InvalidSettingsException("Invalid xapi source in file://" + schemaFile.getAbsolutePath(), e);
        }

        // hm, we're getting duplication of root schema as :name and :name:schema.xapi...
        // TODO: find out if above comment is even true, and do we even care?

        final DefaultSchemaMetadata result = parseSchemaElement(parent, metadata, expr, explicitPlatform);
        result.setSchemaLocation(schemaFile.getPath());
        return result;
    }

    default File normalizeSchemaFile(File relativeRoot, File schemaFile) {
        if (!schemaFile.exists()) {
            if (schemaFile.isAbsolute()) {
                throw new IllegalArgumentException("Non-existent absolute-path xapiSchema file " + schemaFile);
            }
            schemaFile = new File(relativeRoot, schemaFile.getPath());
        }
        if (schemaFile.isDirectory()) {
            schemaFile = new File(schemaFile, "schema.xapi");
        }
        return schemaFile;
    }

    default DefaultSchemaMetadata parseSchemaElement(
            DefaultSchemaMetadata parent,
            final DefaultSchemaMetadata metadata,
            UiContainerExpr schema,
            final String explicitPlatform) {
        File schemaFile = metadata.getSchemaFile();
        ComposableXapiVisitor.<DefaultSchemaMetadata>whenMissingFail(XapiSchemaParser.class)
                .withUiContainerRecurse(In2.ignoreAll())
                .withNameExpr((ctr, meta)-> {
                    if (!ctr.getName().equals("xapi-schema")) {
                        throw new IllegalArgumentException("Bad schema file, " + (schemaFile == null ? "<virtual>" : schemaFile.getAbsolutePath()) + "; " +
                                "does not start with <xapi-schema; instead, starts with: " + ctr.getName() + ":\n" + ctr.toSource());
                    }
                    return false;
                })
                .withUiAttrTerminal(readProjectAttributes(metadata, explicitPlatform))
                .visit(schema, metadata);
        // we should consider flushing a work queue here.

        schema.addExtra("xapi-schema-meta", metadata);
        return metadata;
    }

    default DefaultSchemaMetadata parseProjectElement(
            DefaultSchemaMetadata parent,
            final DefaultSchemaMetadata metadata,
            UiContainerExpr schema,
            final String explicitPlatform) {

        Pointer<DefaultSchemaMetadata> targetMetadata = Pointer.pointerTo(metadata);
        ComposableXapiVisitor.<DefaultSchemaMetadata>whenMissingFail(XapiSchemaParser.class)
                .withUiContainerRecurse(In2.ignoreAll())
                .withNameTerminal((ctr, meta)-> {
                    // the only name we visit is the <opening-element attrName=not-visited /opening-element>
                    metadata.setName(ctr.getName());
                })
                .withUiAttrTerminal(readProjectAttributes(targetMetadata.out1(), explicitPlatform))
                .visit(schema, metadata);
        schema.addExtra("xapi-schema-meta", metadata);
        return metadata;
    }

    default In2<UiAttrExpr, DefaultSchemaMetadata> readProjectAttributes(final DefaultSchemaMetadata metadata, final String explicitPlatform) {
        return (attr, meta)->{
            switch (attr.getNameString()) {
                case "multiplatform":
                    metadata.setExplicitMultiplatform("true".equals(attr.getStringExpression(false)));
                case "virtual":
                    verifySimpleValue(meta, attr.getExpression());
                case "parentPath":
                    // ignored, only apply to xapi-schema. Should likely be a static set checked in `default:`
                    break;
                case "shortenPaths":
                    // store a boolean which decides whether or not multi-platform projects get a parent gradle project; ie: :extra:project:segment
                    break;
                case "applyTemplate":
                    // TODO: find a template from current/ancestor SchemaMetadata, and copy it into this project.
                    break;
                case "templates":
                    // TODO: store a template object, so root projects can define settings without applying them.
                    break;
                case "repos":
                case "repositories":
                    addRepositories(meta, attr.getExpression());
                    break;
                case "platforms":
                    // definition of platforms
                    addPlatforms(meta, attr.getExpression());
                    if (X_String.isNotEmpty(explicitPlatform)) {
                        meta.trimPlatforms(explicitPlatform);
                    }
                    break;
                case "modules":
                    // definition of modules per platform
                    addModules(meta, attr.getExpression());
                    break;
                case "projects":
                    // definition of child projects
                    addProjects(meta, attr.getExpression(), metadata);
                    break;
                case "external":
                    // definition of external dependencies (move to settings.xapi?)
                    addExternal(meta, attr.getExpression());
                    break;
                case "defaultRepoUrl":
                    // definition of the default repo url to use for external dependency resolution
                    addDefaultRepoUrl(meta, attr.getExpression());
                    break;
                case "schemaLocation":
                    // location of a generated schema script. If it's a directory, a file named build.gradle will be created.
                    addSchemaLocation(meta, attr.getExpression());
                    break;
                case "name":
                    // the name of the root project, for use it paths
                    meta.setName(attr.getString(false, true));
                    break;
                case "group":
                    // the group of the project, for use in publishing / dependency references
                    meta.setGroup(attr.getString(false, true));
                    break;
                case "version":
                    // the group of the project, for use in publishing / dependency references
                    meta.setVersion(attr.getString(false, true));
                    break;
                case "require":
                case "requires":
                    addRequires(meta, PlatformModule.UNKNOWN, attr.getExpression());
                    break;
                case "inherit":
                    boolean inherit = Boolean.parseBoolean(attr.getString(false, true));
                    meta.setInherit(inherit);
                    break;
                case "description":
                    meta.setDescription(attr.getString(false, true));
                    break;
                case "path":
                    meta.setDiskPath(attr.getString(false, true));
                    break;
                default:
                    throw new UnsupportedOperationException("Attributes named " + attr.getNameString() + " are not (yet) supported");
            }
        };
    }

    default void verifySimpleValue(final DefaultSchemaMetadata meta, Expression expression) {
        try {
            ComposableXapiVisitor.whenMissingFail(XapiSchemaParser.class)
                    .withNameOrStringOrType(In2.ignoreAll());
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException("Invalid xapi schema " + meta.getPath() + " file " + meta.getSchemaFile().getAbsolutePath(), e);
        }
    }

    default void addRequires(final DefaultSchemaMetadata meta, final PlatformModule platMod, Expression expression) {

        ComposableXapiVisitor<XapiSchemaParser> v = ComposableXapiVisitor.onMissingFail(XapiSchemaParser.class);
        v
                .withJsonContainerRecurse(In2.ignoreAll())
                .withJsonPairTerminal((pair, me)->{
                    insertDependencyRaw(meta, pair, platMod);
                })
        ;
        expression.accept(v, this);
        /*
    requires = {
        project: projName
        internal: [buildName,] projName [,'platName'?:'main'] [,'modName'?:'main']
        external: gId:aId:v:classifier [,'platName'?:'main'] [,'modName'?:'main']
    }
        */
    }

    default void insertDependencyRaw(DefaultSchemaMetadata meta, JsonPairExpr pair, PlatformModule platMod) {
        if (pair.getKeyExpr() instanceof IntegerLiteralExpr) {
            // requires is in "array form":
            // requires = [ 'a', 'b' ]
            // which implies, by default, requires = { project: [ 'a', 'b' ] }
            // TODO: add optional structure if transitivity / other values are desired.  requires = [ { name: 'a', transitivity: 'api' }, ... ]
            meta.addDependency(DependencyType.project, platMod, pair);
        } else {
            String type = pair.getKeyString();
            DependencyType t = DependencyType.unknown;
            String coord = null;
            for (DependencyType value : DependencyType.values()) {
                if (type.startsWith(value.name())){
                    if (value.name().equals(type)) {
                        t = value;
                        break;
                    }
                    coord = type.substring(value.name().length());
                    if (coord.startsWith("_")) {
                        coord = coord.substring(1);
                    } else if (Character.isUpperCase(coord.charAt(0))) {
                        coord = Character.toLowerCase(coord.charAt(0)) +
                                (coord.length() == 1 ? "" : coord.substring(1));
                    }
                    break;
                }
            }
            meta.addDependency(t, platMod.edit(null, coord), pair);
        }
    }

    default void addPlatforms(DefaultSchemaMetadata meta, Expression expression) {
        /*
    platforms = [
        <main />,
        <jre replace = "main" />,
        <gwt replace = "main" />,
    ]
        */
        final ComposableXapiVisitor<?> visitor = whenMissingFail(XapiSchemaParser.class)
                .withUiContainerTerminal((el, val) -> {
                    meta.addPlatform(el);
                })
                .nameOrString(platName ->
                        meta.addPlatform(new UiContainerExpr(platName))
                );
        if (expression instanceof JsonContainerExpr) {
            final JsonContainerExpr json = (JsonContainerExpr) expression;
            if (json.isArray()) {
                // an array of elements:
                // [ <main />, <gwt replace="main" />, <jre replace=main />, ... ]
                visitor
                        .withJsonArrayRecurse(In2.ignoreAll(), false)
                        .withJsonPairRecurse(In2.ignoreAll())
                        .withUiAttrRecurse(In2.ignoreAll())
                        .withIntegerLiteralTerminal(In2.ignoreAll())
                        .visit(json, null);
            } else {
                // a map from name to replace= values:
                // { main: "", gwt: "main", jre: "main", etc: "..." }
                whenMissingFail(XapiSchemaParser.class)
                        .withUiAttrTerminal((attr, val) -> {
                            String platName = attr.getNameString();
                            attr.accept(
                                    whenMissingFail(XapiSchemaParser.class)
                                            .nameOrString(replace -> {
                                                final UiContainerExpr expr = new UiContainerExpr(platName);
                                                if (!replace.isEmpty()) {
                                                    expr.addAttribute("replace", NameExpr.of(replace));
                                                }
                                                meta.addPlatform(expr);
                                            })
                                    , val);
                        })
                        .visit(json, null);
            }
        } else if (expression instanceof UiContainerExpr) {
            expression.accept(visitor, null);
        } else if (expression instanceof NameExpr || expression instanceof LiteralExpr){
            expression.accept(whenMissingFail(XapiSchemaParser.class)
                    .nameOrString(name -> {
                        final UiContainerExpr expr = new UiContainerExpr(name);
                        meta.addPlatform(expr);
                    }), null);
        } else {
            throw new InvalidSettingsException("Invalid platforms expression " + expression.getClass() +" :\n" + expression.toSource());
        }
    }
    default void addRepositories(DefaultSchemaMetadata meta, Expression expression) {
        /*
    repositories = [
        mavenCentral(),
        { maven: { name: "blah", url: "blah" } },
    ]
        */
        final ComposableXapiVisitor<?> visitor = whenMissingFail(XapiSchemaParser.class)
                .withUiContainerTerminal((el, val) -> {
                    meta.addRepositories(el);
                })
                .withJsonContainerExpr((json, val) -> {
                    if (json.isArray()) {
                        return true;
                    }
                    throw new IllegalArgumentException("{Json: containers} are not supported, instead use <literal value=`maven { url 'blah' }` /literal> instead. ");
                })
                .withMethodCallExprTerminal((call, val) -> {
                    // convert this method call into a special ui-expression: <literal value=mthdCall() /literal>
                    final UiContainerExpr expr = new UiContainerExpr("literal");
                    expr.addAttribute("value", call);
                    meta.addRepositories(expr);
                })
                .nameOrString(mvnUrl -> {
                    // convert a plain name into a maven repo
                    final UiContainerExpr expr = new UiContainerExpr("maven");
                    expr.addAttribute("url", StringLiteralExpr.stringLiteral(mvnUrl));
                    expr.addAttribute("name", StringLiteralExpr.stringLiteral(
                            mvnUrl.replace("http://", "").replace("https://", "")
                                    .split("/")[0]
                    ));
                    meta.addPlatform(new UiContainerExpr(mvnUrl));
                });
        expression.accept(visitor, null);
    }

    default void addModules(DefaultSchemaMetadata meta, Expression expression) {
        addModules(meta, expression, In1.ignored());
    }
    default void addModules(DefaultSchemaMetadata meta, Expression expression, In1<UiContainerExpr> massager) {
        /*
    modules can be a single big list of all elements:
    modules = [
        <main require = [ api, spi ] />,
        <sample require = "main" published = true />,
        // purposely mixing strings and name references, to ensure visitor is robust
        <testTools require = main published = true />,
        <test require = ["sample", testTools ] />,
    ]

    or simply, the default:
    modules = main

    as well as simply listing many modules=attributes:
    <xapi-schema
    modules = <main require = [api, spi ] />
    modules = <api />
    modules = spi
    modules = [ <test require = testFixtures />, <testFixtures require = main /> ]
    /xapi-schema>

    TODO: conditional modules, perhaps w/ generator-time macros to statically analyze methods like fileExists("path"):
    modules = fileExists("src/api") ?  [ <api ... />, <main requires=api /> ] : <main />
    // just got to make sure that re-declaring a module is additive, rather than destructive
        */
        final ComposableXapiVisitor<?> visitor = whenMissingFail(XapiSchemaParser.class, ()->"Expected <elements/> or \"strings\" or names")
                .withUiContainerTerminal((el, val) -> {
                    String modName = el.getName();
                    massager.in(el);
                    meta.addModule(modName, el);
                })
                .nameOrString(modName -> {
                    final UiContainerExpr el = new UiContainerExpr(modName);
                    massager.in(el);
                    meta.addModule(modName, el);
                });
        if (expression instanceof JsonContainerExpr) {
            final JsonContainerExpr json = (JsonContainerExpr) expression;
            if (json.isArray()) {
                // an array of elements:
                // [ <main />, <gwt require="main" />, <jre require=main />, ... ]
                visitor
                        .withJsonArrayRecurse(In2.ignoreAll(), false)
                        .withJsonPairRecurse(In2.ignoreAll())
                        .withUiAttrRecurse(In2.ignoreAll())
                        .withIntegerLiteralTerminal(In2.ignoreAll())
                        .visit(json, null);
            } else {
                // a map from name to require= values:
                // { main: "", gwt: "main", jre: "main", etc: "..." }
                whenMissingFail(XapiSchemaParser.class, ()->"At least one attributes=required in json container " + expression.toSource())
                        .withUiAttrTerminal((attr, val) -> {
                            String platName = attr.getNameString();
                            attr.accept(
                                    whenMissingFail(XapiSchemaParser.class, ()->"Attribute " + platName + " may only =\"string\" or =name")
                                            .nameOrString(require -> {
                                                final UiContainerExpr expr = new UiContainerExpr(platName);
                                                if (!require.isEmpty()) {
                                                    expr.addAttribute("requires", NameExpr.of(require));
                                                }
                                                massager.in(expr);
                                                meta.addModule(platName, expr);
                                            })
                                    , val);
                        })
                        .visit(json, null);
            }
        } else if (expression instanceof UiContainerExpr) {
            expression.accept(visitor, null);
        } else if (expression instanceof NameExpr || expression instanceof LiteralExpr){
            expression.accept(whenMissingFail(XapiSchemaParser.class)
                    .nameOrString(name -> {
                        final UiContainerExpr expr = new UiContainerExpr(name);
                        meta.addModule(name, expr);
                    }), null);
        } else {
            throw new InvalidSettingsException("Invalid modules expression " + expression.getClass() +" :\n" + expression.toSource());
        }

    }
    default void addProjects(DefaultSchemaMetadata meta, Expression expression, DefaultSchemaMetadata ancestor) {
        final ComposableXapiVisitor<DefaultSchemaMetadata> v = ComposableXapiVisitor.whenMissingIgnore(XapiSchemaParser.class);
        boolean[] multiplatform = {meta.isMultiPlatform()}; // default to multi-platform if this schema is multiplatform
        boolean[] virtual = {false};

        final In2<UiContainerExpr, DefaultSchemaMetadata> addProject = (module, parent)-> {
            final ListLike<UiContainerExpr> projects;
            if (meta.getProjects() == null) {
                projects = X_Jdk.listArrayConcurrent();
                meta.setProjects(projects);
            } else {
                projects = meta.getProjects();
            }
            boolean inherit = true;
            if (module.hasAttribute("inherit")) {
                inherit = "true".equals(module.getAttributeRequiredString("inherit"));
            }
            if (inherit) {
                if (!module.hasAttribute("virtual")) {
                    module.addAttribute("virtual", BooleanLiteralExpr.boolLiteral(virtual[0]));
                }
                if (Boolean.TRUE.equals(meta.isExplicitMultiplatform()) && !module.hasAttribute("multiplatform")) {
                    module.addAttribute("multiplatform", BooleanLiteralExpr.boolLiteral(true));
                } else if (!module.hasAttribute("multiplatform")) {
                    module.addAttribute("multiplatform", BooleanLiteralExpr.boolLiteral(multiplatform[0]));
                }
            }
            String rootPath = meta.getRoot().getPath();
            String myPath = meta.getPath();
            String parentPath = myPath.replace(rootPath, "");
            if (X_String.isNotEmpty(parentPath)) {
                module.addAttribute("parentPath", StringLiteralExpr.stringLiteral(parentPath));
            }
            projects.add(module);
        };

        v   .withJsonContainerRecurse(In2.ignoreAll())
                .withJsonPairTerminal((type, meta1) -> {
                    if (virtual[0]) {
                        // we should expect an array of virtual parent-project names: [ "ui", "logs", "etc" ]
                        // or a map of parent-project: child-project names: { ui: [api, html, autoui, ], logs: [api, jre, web] }

                    }
                    if (type.getKeyExpr() instanceof IntegerLiteralExpr) {
                        type.getValueExpr().accept(
                                ComposableXapiVisitor.<DefaultSchemaMetadata>whenMissingFail(XapiSchemaParser.class)
                                        .withUiContainerTerminal(addProject)
                                        .withNameOrStringOrType((name, meta2) -> {
                                            // we have a project to add...
                                            UiContainerExpr newProject = new UiContainerExpr(name);
                                            addProject.in(newProject, meta2);
                                        })
                                , meta1);
                        return; // source is an array, just carry on.
                    }
                    String key = type.getKeyString().toLowerCase();
                    switch (key) {
                        case "parentPath":
                            break;
                        case "multiplatform":
                        case "multi":
                            // children are default-multi-platform.
                            multiplatform[0] = true;
                            virtual[0] = false;
                            break;
                        case "standalone":
                        case "single":
                        case "singleplatform":
                            multiplatform[0] = false;
                            virtual[0] = false;
                            break;
                        case "virtual":
                            multiplatform[0] = false;
                            virtual[0] = true;
                            break;
                        default:
                            throw new IllegalArgumentException("Cannot understand json key " + type.getKeyString() + " of:\n" + type.toSource());
                    }
                    type.getValueExpr().accept(v, meta);
                })
                .withUiContainerTerminal(addProject)
        // TODO allow converting json { list: ..., of: ..., elements: ...} into array [ <list />, <of />, <elements /> ] form.
        // This should probably be a method in ComposableXapiVistitor.
        ;
        expression.accept(v, meta);

    }

    default void addExternal(DefaultSchemaMetadata meta, Expression expression) {
        ComposableXapiVisitor<DefaultSchemaMetadata> v = whenMissingFail(XapiSchemaParser.class);
        v  .withJsonArrayRecurse(In2.ignoreAll())
                .withUiContainerTerminal(meta::addExternal);
        expression.accept(v, meta);
        /*

    // declare any external dependencies here,
    // so we can handle pre-emptively syncing jars (and maybe source checkouts) to a local cache,
    // then just reference these "blessed artifacts" w/out versions anywhere;
    // leaving it up to the system
    external = [
        // preload elements will be downloaded once, on build startup, into a local filesystem repository (xapi.repo)
        <preload
            name = "gwt"
            url = "https://wti.net/repo" // optional if defaultRepoUrl is set.
            version = "2.8.0" // optional; required in artifacts children if not present
            platforms = [ "gwt" ] // optional; limit by platform
            modules = null // optional; limit by module
            inherited = true // optional; default is true: derivation of platform/modules inherit these artifacts
            artifacts = { // map of groupId : artifactId [ : version ] (version required if not set in preload tag).
                "com.google.gwt" : [ // if version is set, an array, otherwise, a json map
                    "gwt-user",
                    "gwt-dev",
                    "gwt-codeserver",
                ]
            }
        /preload>
        ,
        */
    }

    default void addDefaultRepoUrl(DefaultSchemaMetadata meta, Expression expression) {
        // add a string describing the default repo url
        expression.accept(
                whenMissingFail(XapiSchemaParser.class)
                        // consider supporting method calls and the like here too...
                        .nameOrString(meta::setDefaultUrl)
                        .withMethodCallExpr((expr, ignored) -> {
                            if (!expr.getArgs().isEmpty()) {
                                throw new IllegalArgumentException("defaultRepoUrl methods cannot take arguments! you sent " + expr.toSource());
                            }
                            return true;
                        })
                , null);
    }

    default void addSchemaLocation(DefaultSchemaMetadata meta, Expression expression) {
        // define where to produce a generated schema.  default is $meta.schemaFile.parentDir/schema.gradle
        expression.accept(
                whenMissingFail(XapiSchemaParser.class)
                        .nameOrString(meta::setSchemaLocation)
                , null);
    }

    default void loadMetadata(SchemaMap map, SchemaProject project, DefaultSchemaMetadata metadata, final XapiSchemaParser parser, final String explicitPlatform) {
        loadPlatforms(project, metadata, parser, explicitPlatform);
        loadModules(project, metadata, parser);
        loadExternals(project, metadata);
        final ListLike<UiContainerExpr> projects = metadata.getProjects();
        if (projects != null) {
            map.loadProjects(project, this, metadata, explicitPlatform);
        }
        loadRepositories(map, project, metadata);
        loadDependencies(map, project, metadata);
    }

    default void loadRepositories(SchemaMap map, SchemaProject project, DefaultSchemaMetadata metadata) {
        final Iterable<? extends UiContainerExpr> repos = metadata.getRepositories();
        if (repos == null) {
            return;
        }
        for (UiContainerExpr repo : repos) {
            if ("literal".equals(repo.getName())) {
                final Maybe<UiAttrExpr> value = repo.getAttribute("value").ifAbsentThrow(() ->
                        new IllegalArgumentException("A <literal/> repository must contain exactly one attribute: value=")
                );
                final ComposableXapiVisitor<Object> vis = whenMissingFail(XapiSchemaParser.class)
                        .nameOrString(val -> {
                            // alright... add some literal repository support...
                        });
                value.get().getExpression().accept(vis, null);
            } else {
                // This is a structured repository declaration.
                String name = repo.getName();
                final Maybe<UiAttrExpr> url = repo.getAttribute("url");
                for (UiAttrExpr attr : repo.getAttributes()) {
                    if (!"url".equals(attr.getNameString())) {
                        throw new IllegalArgumentException("The only valid structure of a repository element is <name url=\"blah\" />. Use <literal value=\"maven { name 'blah' }\" instead.");
                    }
                }
                // ok, now we have a name and url. Add repository declaration.

            }
        }

    }
    default void loadDependencies(SchemaMap map, SchemaProject project, DefaultSchemaMetadata metadata) {
        final IndexNodePool nodepool = map.getNodePool();
        DependencyMap<CharSequence> depMap = new DependencyMap<>();
        depMap.put(DependencyKey.group, LazyString.nullableString(metadata::getGroup));
        depMap.put(DependencyKey.version, LazyString.nullableString(metadata::getVersion));

        for (DependencyType type : DependencyType.values()) {
            final MultiList<PlatformModule, Expression> deps;
            switch (type) {
                case unknown:
                    // TODO: allow unknowns to search multiple locations?
                    continue;
                case internal:
                    deps = metadata.getDepsInternal();
                    break;
                case project:
                    deps = metadata.getDepsProject();
                    break;
                case external:
                    deps = metadata.getDepsExternal();
                    break;
                default:
                    throw new UnsupportedOperationException("DependencyType " + type + " not supported yet");
            }
            if (deps == null || deps.isEmpty()) {
                continue;
            }

            Log.tryLog(XapiSchemaParser.class, this, LogLevel.TRACE,
                    project.getPathGradle(), " adding " + type + " dependencies: ", deps.map(o->o.join("->").replace("\n", " ")));

            final In1Out1<PlatformModule, IndexNode> consumerFactory = nodepool.nodeFactory(getView(), project.getPath());
            for (Out2<PlatformModule, ListLike<Expression>> entry : deps.forEachItem()) {
                final PlatformModule mod = entry.out1();
                // TODO: also account for structured dependencies w/ name, transitivity, etc.

                DependencyMap<CharSequence> localCopy = new DependencyMap<>(depMap);
                localCopy.put(DependencyKey.platformModule, mod);
                localCopy.put(DependencyKey.category, type);

                SizedIterable<SchemaDependency> extracted = entry.out2().map(expr -> {
                    Do undo = Do.NOTHING;
                    if (expr instanceof HasAnnotationExprs) {
                        final Iterable<? extends AnnotationExpr> annos = ((HasAnnotationExprs) expr).getAnnotations();
                        if (annos != null) {
                            for (AnnotationExpr annotation : annos) {
                                String annoName = annotation.getNameString();
                                final DependencyKey key;
                                try {
                                    key = DependencyKey.valueOf(annoName);
                                } catch (IllegalArgumentException e) {
                                    throw new IllegalArgumentException("Invalid annotation " + annotation.toSource()
                                            + " in project " + project.getPathGradle() + " - " + metadata.getSchemaLocation()
                                            , e);
                                }
                                final CharSequence value = annotation.getMembers().map(
                                        (m)->{
                                            final Expression annoValue = m.getValue();
                                            if (annoValue == null) {
                                                return "true";
                                            }
                                            if (key == DependencyKey.closure) {
                                                if (annoValue instanceof StringLiteralExpr) {
                                                    return ((StringLiteralExpr) annoValue).getValue();
                                                }
                                            }
                                            return annoValue.toSource();
                                        }
                                ).join("");
                                final CharSequence was = localCopy.put(key, value.length() == 0 ? "true" : value);
                                if (was == null) {
                                    undo = undo.doAfter(()-> localCopy.remove(key));
                                } else {
                                    undo = undo.doAfter(()-> localCopy.put(key, was));
                                }
                            }
                        }
                    }

                    final SizedIterable<SchemaDependency> result = extractDependencies(localCopy, expr, project, mod);
                    undo.done();
                    return result;
                }
                ).flatten(In1Out1.identity()).cached();
                Log.loggerFor(XapiSchemaParser.class, this)
                        .log(XapiSchemaParser.class, LogLevel.DEBUG, metadata.getPath(), " adding deps ", extracted, " to platform ", mod);
                final SetLike<String> seenDeps = X_Jdk.setLinked();

                for (final SchemaDependency dep : extracted) {
                    final String depKey = dependencyDedupeKey(dep);
                    if (!seenDeps.addIfMissing(depKey)) {

                        continue;
                    }
                    // need to validate that dependencies point to valid targets!
                    final IndexNode consumerNode = consumerFactory.io(mod);
                    map.whenResolved(()->{
                        switch (dep.getType()) {
                            case external:
                                consumerNode.addLiveness(LivenessReason.has_dependencies);
                                break;
                            case project:
                                String path = dep.getName().startsWith(":") ? dep.getName() : ":" + dep.getName();
                                if (map.hasGradleProject(path)) {
                                    final SchemaProject otherProject = map.getProject(dep.getName());
                                    final ModuleIdentity otherNodeId = nodepool.getIdentity(getView(), otherProject.getPathGradle(), dep.getCoords());
                                    final IndexNode projectDepNode = nodepool.getNode(otherNodeId);

                                    projectDepNode.addLiveness(LivenessReason.is_dependency);
                                    // TODO: need to make this form of liveness conditional on this node being consumed,
                                    // at least if it's a non-main platform
                                    consumerNode.addLiveness(LivenessReason.has_dependencies);
                                    consumerNode.include(projectDepNode);
                                } else {
                                    consumerNode.addLiveness(LivenessReason.has_dependencies);
                                }
                                break;
                            case internal:
                                // record the internal dependency for indexNode
                                final IndexNode internalDepNode = consumerFactory.io(dep.getCoords());
                                // internal is not explicitly live, but do record the dependency
                                consumerNode.include(internalDepNode);
                                break;
                        }
                    });
                    insertDependencies(project, metadata, mod, dep);
                }
            }
            // do not insert new code here w/o considering the early continue; above
        }

    }

    default String dependencyDedupeKey(final SchemaDependency dep) {
        // Keep this stable + conservative; include anything that changes semantics.
        return String.valueOf(dep.getType()) + '|' +
                dep.getCoords() + '|' +
                dep.getTransitivity() + '|' +
                dep.getGNV() + '|' +
                dep.getExtraGnv() + '|' +
                dep.getClosureConfig();
    }

    default SizedIterable<String> extractName(Expression expr) {
        return ComposableXapiVisitor.onMissingFail(XapiSchemaParser.class)
                // hm... we probably need to accept <elements /> as well as "names".
                .extractNames(expr, this);
    }

    default SizedIterable<SchemaDependency> extractDependencies(DependencyMap<CharSequence> deps, Expression expr, final SchemaProject project, final PlatformModule mod) {
        ChainBuilder<SchemaDependency> dependencies = Chain.startChain();
        final ComposableXapiVisitor<XapiSchemaParser> vis = ComposableXapiVisitor.onMissingFail(XapiSchemaParser.class);
        expr.accept(vis
                .withJsonPairTerminal((pair, parser) -> {
                    // we made it here... look for annotations to apply to deps map.
                    List<AnnotationExpr> annos = pair.getAnnotations();
                    absorbAnnotations(deps, annos);

                    String type = pair.getKeyString();
                    final CharSequence is;
                    final DependencyKey depType;
                    final MappedIterable<Expression> exprs;
                    switch (type) {
                        case "internal":
                        case "project":
                        case "external":
                        case "unknown":
                            is = DependencyType.valueOf(type); // we should keep track of what "mode" we are in, for special value handling, later.
                            depType = DependencyKey.category;
                            exprs = SingletonIterator.singleItem(pair.getValueExpr());
                            deps.put(DependencyKey.name, pair.getKeyString());
                            break;
                        case "module":
                        case "platform":
                            throw new IllegalArgumentException(type + " is not yet supported in SchemaParser.extractDependencies()");
//                        break;
                        default:
                            // if there is a string, it may be a key to a known module name.
                            // in this case, we are applying the dependency in the value element to a particular resolved module name:
                            // i.e.: gwtApi : { project: { something : gwtMain } }
                            // will put :something:gwtMain on the classpath of our project:gwtApi configurations.
                            // arguable, we should maybe require `module: { gwtApi : { project: { actual : deps } } }`,
                            // but it's already too {}-y already.
                            // platform: { gwt : { module : { api : { project: { actual : deps } } } }
                            // really ugly on one line, but nice and declarative, at least.
                            final Expression value = pair.getValueExpr();
                            if (!(value instanceof JsonContainerExpr)) {
                                throw new IllegalArgumentException("platformModule-specific dependency " + type + " may only have json [array] or {map:children}. Debugging: " + expr.toSource());
                            }
                            JsonContainerExpr json = (JsonContainerExpr) value;
                            depType = DependencyKey.platformModule;
                            exprs = json.getValues();
                            is = pair.getKeyString();
                    }
                    final CharSequence was = deps.put(depType, is);
                    try {
                        exprs.forAll(Expression::accept, vis, parser);
                    } finally {
                        if (was == null) {
                            deps.remove(depType);
                        } else if (is != was) {
                            deps.put(depType, was);
                        }
                    }
                })
                .withJsonContainerTerminal((container, parser) -> {
                    // expect either a list of "use sane defaults" for optional values, or a map of specific values.
                    if (container.isArray()) {
                        // just a list, add the items up!
                        container.getValues().forAll(e->e.accept(vis, parser));
                    } else {
                        // expect a map from name to plat:mod
                        for (JsonPairExpr pair : container.getPairs()) {
                            String name = pair.getKeyString();
                            for (String value : whenMissingFail(XapiSchemaParser.class)
                                    .extractNames(pair.getValueExpr(), parser)) {
                                // Internal maps bind platform to module in the current project.
                                // Use the scalar path so node identity, liveness and output agree.
                                if (deps.get(DependencyKey.category) == DependencyType.internal) {
                                    StringLiteralExpr.stringLiteral(name + ":" + value).accept(vis, parser);
                                    continue;
                                }
                                PlatformModule platMod = PlatformModule.parse(value);
                                CharSequence was = deps.put(DependencyKey.platformModule, platMod);
                                // delegate actually building a dependency and adding it to returned list
                                StringLiteralExpr.stringLiteral(name).accept(vis, parser);
                                if (was == null) {
                                    deps.remove(DependencyKey.platformModule);
                                } else {
                                    deps.put(DependencyKey.platformModule, was);
                                }
                            }

                        }
                    }
                })
                .withEnclosedExprTerminal((enclosed, parser) -> {
                    final Expression inner = enclosed.getInner();
                    final String rawExpr;
                    if (inner instanceof JsonContainerExpr && ((JsonContainerExpr) inner).isArray()) {
                        final StringBuilder b = new StringBuilder();
                        for (JsonPairExpr item : ((JsonContainerExpr) inner).getPairs()) {
                            b.append(item.getValueExpr().toSource());
                            b.append(" ");
                        }
                        rawExpr = b.toString();
                    } else {
                        rawExpr = enclosed.getInner().toSource();
                    }
                    CharSequence typeStr = deps.get(DependencyKey.category);
                    if (typeStr == null) {
                        typeStr = DependencyType.unknown;
                    }
                    DependencyType type = DependencyType.valueOf(typeStr.toString());

                    SchemaDependency dep = new SchemaDependency(type, PlatformModule.RAW, "", "", rawExpr);

                    final CharSequence transitive = deps.get(DependencyKey.transitive);
                    if (transitive == null) {
                        dep.setTransitivity(Transitivity.impl);
                    } else if ("true".equals(transitive.toString())) {
                        dep.setTransitivity(Transitivity.api);
                    } else if ("false".equals(transitive.toString())) {
                        dep.setTransitivity(Transitivity.compile_only);
                    } else {
                        dep.setTransitivity(Transitivity.valueOf(transitive.toString().replace("\"", "")));
                    }
                    final CharSequence closure = deps.get(DependencyKey.closure);
                    if (closure != null) {
                        dep.setClosureConfig(closure.toString());
                    }

                    dependencies.add(dep);
                })
                .withNameOrStringOrType((name, parser) -> {
                    DependencyMap<CharSequence> localCopy = new DependencyMap<>(deps);
                    localCopy.put(DependencyKey.name, name);
                    CharSequence typeStr = deps.get(DependencyKey.category);
                    if (typeStr == null) {
                        typeStr = DependencyType.unknown;
                    }
                    DependencyType type = DependencyType.valueOf(typeStr.toString());

                    CharSequence platModStr = deps.get(DependencyKey.platformModule);
                    if (platModStr == null || platModStr.length() == 0) {
                        platModStr = PlatformModule.defaultPlatform;
                    }

                    PlatformModule platMod;
                    if (platModStr instanceof PlatformModule) {
                        platMod = (PlatformModule) platModStr;
                    } else {
                        platMod = PlatformModule.parse(platModStr);
                    }

                    CharSequence gId = deps.getOrDefault(DependencyKey.group, UNKNOWN_VALUE);
                    CharSequence version = deps.getOrDefault(DependencyKey.version, UNKNOWN_VALUE);
                    CharSequence classifier = deps.getOrDefault(DependencyKey.classifier, UNKNOWN_VALUE);
                    CharSequence closure = deps.getOrDefault(DependencyKey.closure, UNKNOWN_VALUE);

                    switch (type) {
                        case internal:
                            // Resolve once, before deduplication. Both node identity and the
                            // name consumed by index and Gradle must describe the same target.
                            // SchemaMap already creates a platform-specific edge for include.
                            final PlatformModule declaration = expr.getExtra(INTERNAL_DECLARATION);
                            if (name.indexOf(':') < 0 && !isSynthetic(expr)) {
                                String owner = declaration == null ? mod.getPlatform() : declaration.getPlatform();
                                name = new PlatformModule(owner, name).toStringStrict();
                            }
                            platMod = platMod.edit(name);
                            // A blanket requirement is expanded for every module, including
                            // its provider. Only skip that inferred edge. Internal targets
                            // share the project, so compare both platform and module.
                            if (declaration != null && declaration.getModule() == null && mod.equals(platMod)) {
                                return;
                            }
                            break;
                        case external:
                            // extract gId and version from name, reducing name to a simple(r) string
                            String[] bits = name.split(":");
                            switch (bits.length) {
                                case 4:
                                    // g:n:v:c
                                    classifier = bits[3];
                                case 3:
                                    // g:n:v
                                    version = bits[2];
                                    // fallthrough
                                case 2:
                                    // g:n
                                    gId = bits[0];
                                    name = bits[1];
                                    break;
                                default:
                                    throw new IllegalArgumentException(
                                            "Invalid external dependencies, has " + bits.length + " colons, only 2, 3 or 4 expected in " + name
                                                    + "\nfrom expression:\n" + expr.toSource());
                            }
                            break;
                    }
                    // todo: extract corrected group/version for local projects as well
                    SchemaDependency dep = new SchemaDependency(type, platMod, gId.toString(), version.toString(), name);
                    if (classifier != UNKNOWN_VALUE) {
                        dep.setExtraGnv(classifier.toString());
                    }
                    if (closure != UNKNOWN_VALUE) {
                        dep.setClosureConfig(closure.toString());
                    }
                    final CharSequence transitive = deps.get(DependencyKey.transitive);
                    if (transitive == null) {
                        dep.setTransitivity(Transitivity.impl);
                    } else if ("true".equals(transitive.toString())) {
                        dep.setTransitivity(Transitivity.api);
                    } else if ("false".equals(transitive.toString())) {
                        dep.setTransitivity(Transitivity.compile_only);
                    } else {
                        dep.setTransitivity(Transitivity.valueOf(transitive.toString().replace("\"", "")));
                    }
                    dependencies.add(dep);

                }), null);
        return dependencies.counted();
    }

    default void absorbAnnotations(DependencyMap<CharSequence> deps, List<AnnotationExpr> annos) {
        if (annos == null) {
            return;
        }
        for (AnnotationExpr anno : annos) {
            for (MemberValuePair member : anno.getMembers()) {
                for (String value : whenMissingFail(XapiSchemaParser.class)
                        .extractNamesAndValuesAndTypes(member.getValue(), deps)) {
                    // despite the many loops above, this will, in practice, all be simple @Group("value") constructs.
                    final DependencyKey key;
                    try {
                        key = DependencyKey.valueOf(member.getName());
                    } catch (IllegalArgumentException ignored) {
                        continue;
                    }
                    switch (key) {
                        case platformModule:
                            deps.put(key, PlatformModule.parse(value));
                            break;
                        case category:
                            deps.put(key, DependencyType.valueOf(value));
                            break;
                        default:
                            deps.put(key, value);
                    }
                }
            }

        }

    }

    default void insertDependencies(
            SchemaProject project,
            DefaultSchemaMetadata metadata,
            PlatformModule mod,
            SchemaDependency dep
    ) {
        project.getDependencies().get(mod).add(dep);
    }

    default void loadModules(SchemaProject project, DefaultSchemaMetadata metadata, final XapiSchemaParser parser) {
        int depth = 0;
        for (SchemaProject ancestor = project.getParent(); ancestor != null; ancestor = ancestor.getParent()) {
            depth++;
        }
        final int declarationDepth = depth;
        ListLike<UiContainerExpr> modules = metadata.getModules();
        if (modules == null) {
            modules = X_Jdk.list();
            // should make the default configurable, but ...not today
            modules.add(new UiContainerExpr("main"));
            metadata.setModules(modules);
            return;
        }
        final ListLike<SchemaModule> added = X_Jdk.listArray();
        for (UiContainerExpr module : modules) {
            String name = module.getName();
            if (!project.isMultiplatform()) {
                if (!project.getDefaultModuleName().equals(name)) {
                    continue;
                }
            }
            boolean published = module.getAttribute("published")
                    .mapIfPresent( attr -> "true".equals(attr.getStringExpression(false)))
                    .ifAbsentReturn("main".equals(name)); // TODO: have a previously-configured "default publishing" list of module names
            boolean test = module.getAttribute("test")
                    .mapIfPresent( attr -> "true".equals(attr.getStringExpression(false)))
                    .ifAbsentReturn(false);
            boolean force = module.getAttribute("force")
                    .mapIfPresent( attr -> "true".equals(attr.getStringExpression(false)))
                    .ifAbsentReturn(false);
//            final SetLike<String> include = X_Jdk.setLinked();

            final String publishNamePattern = parser.getProperties().getPublishNamePattern(project.getView(), name);

            In1<Expression> processRequire = requireExpr -> {
                requireExpr.accept(
                        whenMissingFail(XapiSchemaParser.class)
                                .withJsonContainerRecurse(In2.ignoreAll())
                                .withJsonPairTerminal((pair, ctx) -> {
                                    PlatformModule[] platMod = { new PlatformModule("main", name) };
                                    String typeStr = pair.getKeyString();
                                    if ("platform".equals(typeStr)) {
                                        // when a platform dependency is defined, expect value to be a json container
                                        if (pair.getValueExpr() instanceof JsonContainerExpr) {
                                            JsonContainerExpr platformDeps = (JsonContainerExpr) pair.getValueExpr();
                                            whenMissingFail(XapiSchemaParser.class)
                                                    .withJsonContainerRecurse(In2.ignoreAll())
                                                    .withJsonPairTerminal((platform, ignored) -> {
                                                        if (platform.getKeyExpr() instanceof IntegerLiteralExpr) {
                                                            throw new IllegalArgumentException("All platform : {} dependencies MUST be a map; you sent list item: " + platform.getKeyString() + " : " + platform.getValueExpr());
                                                        }
                                                        PlatformModule specificPlatform = platMod[0].edit(platform.getKeyString(), null);
                                                        if (platform.getValueExpr() instanceof JsonContainerExpr) {
                                                            platform.getValueExpr().accept(
                                                                    whenMissingFail(XapiSchemaParser.class)
                                                                            .withJsonContainerRecurse(In2.ignoreAll())
                                                                            .withJsonPairTerminal((dep, ignore) -> {
                                                                                insertDependencyRaw(metadata, dep, specificPlatform);
                                                                            }), ctx);
                                                        } else {
                                                            throw new IllegalArgumentException("Children of a platform : {} dependencies must have maps for values!, you sent " + platform.getKeyString() + " : " + platform.getValueExpr());
                                                        }
                                                    }).visit(platformDeps, ctx);
                                        } else {
                                            throw new IllegalArgumentException("All platform : {} dependencies MUST use a map for a value, you sent: " + pair.getValueExpr());
                                        }
                                    } else {
                                        // if it's not a platform dependency, then the key better be of type DependencyType
//                                final DependencyType type;
//                                try {
//                                    type = DependencyType.valueOf(typeStr);
//                                } catch (IllegalArgumentException e) {
//                                    throw new IllegalArgumentException("Illegal key " + typeStr + " is not 'platform' or any DependencyType enum;" +
//                                            " associated value:\n" + pair.getValueExpr() + "\n" +
//                                            e.getMessage(), e.getCause());
//                                }
                                        // next, apply this dependency to all platforms...
                                        final Maybe<UiAttrExpr> forPlatform = module.getAttribute("forPlatform");
                                        if (forPlatform.isPresent()) {
                                            final ComposableXapiVisitor<Object> vis = whenMissingFail(XapiSchemaParser.class);
                                            vis.nameOrStringOrType(platName -> {
                                                PlatformModule specificPlatform = platMod[0].edit(platName, null);
                                                insertDependencyRaw(metadata, pair, specificPlatform);
                                            });
                                            forPlatform.get().getExpression().accept(vis, null);
                                        } else {
                                            project.forAllPlatforms(perPlat -> {
                                                PlatformModule specificPlatform = platMod[0].edit(perPlat.getName(), null);
                                                insertDependencyRaw(metadata, pair, specificPlatform);
                                            });
                                        }

                                    }

                                    // example module-with-requires:
                                    //    modules = [
                                    //        <main
                                    //            requires = {
                                    //                // A top-level external / internal / project dependency applies to all platforms.
                                    //                // internal dependencies are other modules which, per platform, the current module (main in this example) depends on
                                    //                internal: [ "api", "impl", ], // so, jre8:main depends on jre8:api and jre8:impl.
                                    //                // For all platforms, module $moduleName depends on $perPlatform:$moduleName of the listed projects:
                                    //                project: [ "a", "b", "c" ],
                                    //                // A list of external dependencies assumes either a hit in schema index, or a plain, non-xapi dependency string
                                    //                external: [ "tld.ext:art:1.0" ],
                                    //                // Prefer maps for selecting specific platform:module coordinates.
                                    //                external: { "tld.ext:ifact" : "main:spi" },
                                    //                // for platform-specific dependencies, specify platform, then use a map structure:
                                    //                platform: {
                                    //                    jre8 : {
                                    //                        // external dependencies as arrays will select main:main, unless this g:n:v is present in schema index.
                                    //                        external : [ "tld.ext:something:1.0", "tld.ext:something-else:1.1", ],
                                    //                        // it's best to always use a map and just select what you want specifically.
                                    //                        external : {
                                    //                            "tld.ext:ifact:1.0" : "main:spi",
                                    //                        },
                                    //                        // project lists take the "current platform" (jre8 in this example) over listed project names.
                                    //                        project : [ "x", "y", "z", ],
                                    //                        // use a map to select specific platform / module combinations
                                    //                        project : {
                                    //                              a: "main:spi", b: "main", c: "jre:api", ],
                                    //                        },
                                    //                        // internal is only ever a list of project-local module names
                                    //                        internal : [ "main:api", "impl" ],  // impl == jre8:impl, if not :, assumes current platform, or main, if outside platform:{}
                                    //                    },
                                    //                    jre11: {
                                    //                          // experimental: use annotation to specify defaults.
                                    //                          @Version("2.0")
                                    //                          @Group("tld.ext")
                                    //                          external: [ "name-api", "name-spi", "etc", ],
                                    //                    }
                                    //                }
                                    //            }
                                    //        /main> ]

                                })
                        , metadata);
            };
            // annoying to support both require= and requires=, but it's easy to forget which is which...
            module.getAttribute("requires").mapIfPresent(UiAttrExpr::getExpression).readIfPresent(processRequire);
            module.getAttribute("require").mapIfPresent(UiAttrExpr::getExpression).readIfPresent(processRequire);

            final SchemaModule localMod = new SchemaModule(name, publishNamePattern, X_Jdk.setLinked(), published, test, force);
            module.getAttribute("buildKind").readIfPresent(attr -> {
                final SchemaModule.BuildKind kind = SchemaModule.BuildKind.fromSchema(attr.getStringExpression(false));
                final Maybe<UiAttrExpr> forPlatform = module.getAttribute("forPlatform");
                if (forPlatform.isPresent()) {
                    final ComposableXapiVisitor<Object> visitor = whenMissingFail(XapiSchemaParser.class);
                    visitor.nameOrStringOrType(platform -> localMod.updateBuildKind(platform, kind, declarationDepth));
                    forPlatform.get().getExpression().accept(visitor, null);
                } else {
                    localMod.updateBuildKind(null, kind, declarationDepth);
                }
            });
            final SchemaModule result = insertModule(project, metadata, localMod, module);


            project.forAllPlatforms(plat -> {
                // an include = [ list, "of", modules ] is an automatic internal dependency on said module.
                // we also put these into the SchemaModule.includes list, which is a "very transitive" part of the model.
                // an internal dependency can be scoped down to compile_only, but an includes is the "official" transitive view of model.
                final In1<UiAttrExpr> insertInclude =
                        includeAttr -> {
                            includeAttr.getExpression().accept(
                                    whenMissingFail(XapiSchemaParser.class).extractNamesAndTypes(includeName -> {
                                        if (result.getInclude().addIfMissing(includeName)) {
                                            final UiAttrExpr attrCopy = (UiAttrExpr) includeAttr.clone();
                                            attrCopy.setExpression(StringLiteralExpr.stringLiteral(includeName));
                                            insertModuleIncludes(result, plat.getName(), metadata, attrCopy);
                                        }
                                    })
                                    , metadata
                            );
                        };
//                        In4.in4(this::insertModuleIncludes)
//                        .provide1(schemaMod)
//                        .provide1(plat.getName())
//                        .provide1(metadata)
//                        .useAfterMe(attr-> {
//                            attr.getExpression().accept(
//                                whenMissingFail(XapiSchemaParser.class).extractNames(include::add)
//                                , metadata);
//
//                        });
                module.getAttribute("include").readIfPresent(insertInclude);
                module.getAttribute("includes").readIfPresent(insertInclude);

            });
//
//            project.forAllPlatforms(plat -> {
//                PlatformModule myPlatMod = new PlatformModule(plat.getName(), result.getName());
//                String platReplace = plat.getReplace();
//                if (X_String.isNotEmpty(platReplace)) {
//                    // Need to bind gwt:api to main:api or jre:main to main:main
//                    PlatformModule intoPlatMod = myPlatMod.edit(plat.getReplace(), null);
//                    StringLiteralExpr value = new StringLiteralExpr(intoPlatMod.getPlatform() + ":" + intoPlatMod.getModule());
//                    final JsonPairExpr pair = new JsonPairExpr("internal", value);
//                    insertDependencyRaw(metadata, pair, myPlatMod);
//                }
//                // bind, say, jre:main to jre:api, or main:test to main:main
//                for (String includes : result.getInclude()) {
//                    // build an { internal: "dependency" }
//                    PlatformModule intoPlatMod = myPlatMod.edit(null, includes);
//                    StringLiteralExpr value = new StringLiteralExpr(intoPlatMod.getPlatform() + ":" + intoPlatMod.getModule());
//                    final JsonPairExpr pair = new JsonPairExpr("internal", value);
//                    insertDependencyRaw(metadata, pair, myPlatMod);
//                }
//            });

            added.add(result);
        }
//        // make all required-by-published modules also published.
//        final Set<String> once = new HashSet<>();
//        for (SchemaModule module : added) {
//
//            if (module.isPublished()) {
//                publishChildren(project, module, once);
//            }
//        }

    }
//
//    default void publishChildren(SchemaProject project, SchemaModule module, Set<String> once) {
//        for (String include : module.getInclude()) {
//            if (once.add(include)) {
//
//                final SchemaModule toInclude;
//                try {
//                    toInclude = project.getModule(include);
//                } catch (UnknownDomainObjectException e) {
//                    throw new GradleException("Could not find module " + include + " in project " + project.getPathGradle() +" yet.", e);
//                }
//                if (!toInclude.isPublished()) {
//                    toInclude.updatePublished(true);
//                    publishChildren(project, toInclude, once);
//                }
//            }
//        }
//    }

    default SchemaModule insertModule(SchemaProject project, DefaultSchemaMetadata metadata, SchemaModule module, UiContainerExpr source) {
        return project.addModule(module);
    }

    default void loadPlatforms(SchemaProject project, DefaultSchemaMetadata metadata, final XapiSchemaParser parser, final String explicitPlatform) {
        ListLike<UiContainerExpr> platforms = metadata.getPlatforms();
        if (platforms == null) {
            platforms = X_Jdk.list();
            // should make the default configurable, but ...not today
            platforms.add(new UiContainerExpr("main"));
            metadata.setPlatforms(platforms);
        }

        final String defaultPlatform = project.getDefaultPlatformName();

        // If the target project is NOT multiplatform, we must not introduce extra platforms via inheritance
        // (doing so makes downstream code treat the project like multiplatform, changing gradle path resolution).
        if (!project.isMultiplatform()) {
            UiContainerExpr keep = null;
            for (UiContainerExpr plat : platforms) {
                if (defaultPlatform.equals(plat.getName())) {
                    keep = plat;
                    break;
                }
            }
            if (keep == null) {
                keep = new UiContainerExpr(defaultPlatform);
            }
            platforms = X_Jdk.list();
            platforms.add(keep);
            metadata.setPlatforms(platforms);
        }

        final DefaultSchemaMetadata parent = metadata.getParent();

        // Track which platforms were explicitly declared in *this* metadata before we add inherited ones.
        final SetLike<String> declaredHere = X_Jdk.setLinked();
        final MapLike<String, UiContainerExpr> platformsByName = X_Jdk.mapOrderedInsertion();
        for (UiContainerExpr plat : platforms) {
            declaredHere.add(plat.getName());
            platformsByName.put(plat.getName(), plat);
        }

        // Merge inherited platform definitions from the entire ancestor chain (closest parent first).
        // IMPORTANT: For monoplatform projects, we only merge into the default platform.
        if (parent != null && project.isInherit()) {
            for (DefaultSchemaMetadata ancestor = parent; ancestor != null; ancestor = ancestor.getParent()) {
                final ListLike<UiContainerExpr> ancestorPlatforms = ancestor.getPlatforms();
                if (ancestorPlatforms == null) {
                    continue;
                }
                for (UiContainerExpr ancestorPlat : ancestorPlatforms) {
                    final String platName = ancestorPlat.getName();

                    if (!project.isMultiplatform() && !defaultPlatform.equals(platName)) {
                        continue;
                    }

                    UiContainerExpr target = platformsByName.get(platName);

                    if (target == null) {
                        // (a) missing platform: only legal to add when multiplatform (or it's the default platform).
                        target = new UiContainerExpr(platName);
                        platforms.add(target);
                        platformsByName.put(platName, target);
                    }

                    mergePlatformAst(target, ancestorPlat);
                }
            }
        }

        final ListLike<SchemaPlatform> added = X_Jdk.listArray();

        for (UiContainerExpr platform : platforms) {

            // Hard stop: if somehow we still have extra platforms in a singleplatform project, skip them.

            if (!project.isMultiplatform()) {
                if (!platform.getName().equals(defaultPlatform)) {
                    Log.firstLog(this, project, metadata).log(XapiSchemaParser.class, LogLevel.DEBUG,
                            "loadPlatforms(): skipping non-default platform for singleplatform project. project=", project.getPathGradle(),
                            " platform=", platform.getName(),
                            " defaultPlatform=", defaultPlatform,
                            " schema=", metadata.getSchemaLocation()
                    );
                    continue;
                }
            }

            String name = platform.getName();
            if (!project.isMultiplatform())
            {
                if (!project.getDefaultPlatformName().equals(name))
                {
                    continue;
                }
            }
            boolean published = platform.getAttribute("published")
                    .mapIfPresent(attr -> "true".equals(attr.getStringExpression(false)))
                    .ifAbsentReturn("main".equals(name));
            boolean needSource = platform.getAttribute("needSource")
                    .mapIfPresent(attr -> "true".equals(attr.getStringExpression(false)))
                    .ifAbsentReturn("gwt".equals(name));
            boolean publishSource = platform.getAttribute("publishSource")
                    .mapIfPresent(attr -> "true".equals(attr.getStringExpression(false)))
                    .ifAbsentReturn("gwt".equals(name));
            boolean test = platform.getAttribute("test")
                    .mapIfPresent(attr -> "true".equals(attr.getStringExpression(false)))
                    .ifAbsentReturn(false);
            final SetLike<String> replace = X_Jdk.setLinked();
            In1<Maybe<UiAttrExpr>> processReplace = replaceAttr ->
            {
                if (replaceAttr.isPresent())
                {
                    final ComposableXapiVisitor<Object> addRequire = whenMissingFail(XapiSchemaParser.class);
                    addRequire.nameOrString(replace::add);
                    replaceAttr.get().getExpression().accept(addRequire, metadata);
                }
            };
            processReplace.in(platform.getAttribute("replace"));
            processReplace.in(platform.getAttribute("replaces"));
            final String groupPattern = parser.getProperties().getPublishGroupPattern(project.getView(), name);

            assert replace.isEmpty() || replace.size() == 1 : "Cannot replace more than one other platform; " + name + " tries to replace " + replace;

            // use get-or-create semantics via insertPlatform(), to allow re-declaring a platform in an additive manner.
            final SchemaPlatform result;
            {
                SchemaPlatform tailPlatform = new DefaultSchemaPlatform(name,
                        groupPattern,
                        replace.isEmpty() ? null : replace.first(),
                        published,
                        test);
                result = insertPlatform(project, metadata, tailPlatform, platform);
            }
            result.setSourceConsumed(needSource);
            result.setSourcePublished(needSource || publishSource);
            added.add(result);

            final In1<UiAttrExpr> insertModule = In4.in4(this::insertModuleRequires)
                    .provide1(name)
                    .provide1(metadata)
                    .provide2(project::forAllModules);

            platform.getAttribute("requires").readIfPresent(insertModule);
            platform.getAttribute("require").readIfPresent(insertModule);
            // allow each platform to configure individual modules as well.
            Maybe<UiAttrExpr> modules = platform.getAttribute("modules");
            if (modules.isPresent()) {
                // we need to stash something that says "this module configuration applies only to our scoped platform".
                extractModuleForPlatform(platform.getName(), metadata, modules.get(), published);
            }
        }
        if (X_String.isNotEmpty(explicitPlatform)) {
            project.trimPlatforms(explicitPlatform);
        }
        // now, go through all published platforms, and make sure all predecessors are also published.
        final Set<String> onceChildren = new HashSet<>();
        final Set<String> onceSource = new HashSet<>();
        for (SchemaPlatform platform : added) {
            if (platform.isDisabled()) {
                continue;
            }
            if (platform.isPublished()) {
                publishChildren(project, platform, onceChildren);
            }
            if (platform.isSourcePublished()) {
                publishChildrenSource(project, platform, onceSource);
            }
        }
    }


    /**
     * Merge source platform AST into target platform AST.
     * - requires/require are additive (merged into a single attribute expression)
     * - all other attributes are "closest to source wins" (only set if missing on target)
     *
     * Important: we clone expressions from source before attaching them to target, to avoid reparenting AST nodes.
     */
    default void mergePlatformAst(final UiContainerExpr target, final UiContainerExpr source) {
        // Merge requires (additive)
        mergeRequiresAttr(target, source, "requires");
        mergeRequiresAttr(target, source, "require");

        // Merge replace/replaces as UNARY closest-wins (and mutually exclusive):
        // - if target already has either, do nothing
        // - else, take whichever of replace/replaces exists on source
        // Reading an absent attribute can leave an empty key in the multimap.
        if (target.getAttribute("replace").isAbsent() && target.getAttribute("replaces").isAbsent()) {
            final Maybe<UiAttrExpr> singular = source.getAttribute("replace");
            final Maybe<UiAttrExpr> replacement = singular.isPresent() ? singular : source.getAttribute("replaces");
            replacement.readIfPresent(attr -> {
                if (attr.getExpression() != null) {
                    target.addAttribute(false, (UiAttrExpr) attr.clone());
                }
            });
        }

        // Any other attrs: closest-wins.
        for (UiAttrExpr attr : source.getAttributes()) {
            final String name = attr.getNameString();

            if ("requires".equals(name) || "require".equals(name) || "replace".equals(name) || "replaces".equals(name)) {
                continue;
            }
            if (target.hasAttribute(name)) {
                continue;
            }
            final Expression expr = attr.getExpression();
            if (expr != null) {
                target.addAttribute(name, expr.clone());
            }
        }
    }

    default void mergeRequiresAttr(final UiContainerExpr target, final UiContainerExpr source, final String attrName) {
        if (!source.hasAttribute(attrName)) {
            return;
        }
        final Maybe<UiAttrExpr> srcAttr = source.getAttribute(attrName);
        if (!srcAttr.isPresent()) {
            return;
        }
        final Expression srcExpr = srcAttr.get().getExpression();
        if (srcExpr == null) {
            return;
        }

        if (!target.hasAttribute(attrName)) {
            target.addAttribute(attrName, srcExpr.clone());
            return;
        }

        final Maybe<UiAttrExpr> tgtAttr = target.getAttribute(attrName);
        if (!tgtAttr.isPresent()) {
            // defensive: should not happen if hasAttribute is true, but keep behavior safe.
            target.addAttribute(attrName, srcExpr.clone());
            return;
        }

        final Expression tgtExpr = tgtAttr.get().getExpression();
        if (tgtExpr == null) {
            // If target exists but has null expression, replace it with a cloned parent expression.
            tgtAttr.get().setExpression(srcExpr.clone());
            return;
        }

        // Additive merge: attempt structural merge for JsonContainerExpr; otherwise, keep closest (target) and skip.
        mergeRequiresExpressionInPlace(tgtAttr.get(), srcExpr);
    }

    default void mergeRequiresExpressionInPlace(final UiAttrExpr targetAttr, final Expression parentExpr) {
        final Expression childExpr = targetAttr.getExpression();
        if (childExpr instanceof JsonContainerExpr && parentExpr instanceof JsonContainerExpr) {
            final JsonContainerExpr childJson = (JsonContainerExpr) childExpr;
            final JsonContainerExpr parentJson = (JsonContainerExpr) parentExpr;

            // Gross but effective: append parent's pairs into child's container.
            // Downstream dependency extraction already iterates through all pairs/values, so duplicates are tolerated there,
            // and we avoid having multiple UiAttrExpr entries with the same name.
            for (JsonPairExpr pair : parentJson.getPairs()) {
                childJson.getPairs().add((JsonPairExpr)pair.clone());
            }
            return;
        }

        // Fallback: can't structurally merge; leave child expression as "closest wins".
        // (If you want stricter behavior, we can throw here instead.)
    }

    default UiContainerExpr findPlatformDef(final DefaultSchemaMetadata metadata, final String name) {
        final ListLike<UiContainerExpr> plats = metadata == null ? null : metadata.getPlatforms();
        if (plats == null) {
            return null;
        }
        for (UiContainerExpr plat : plats) {
            if (plat != null && name.equals(plat.getName())) {
                return plat;
            }
        }
        return null;
    }

    default void insertModuleIncludes(SchemaModule module, String platform, DefaultSchemaMetadata metadata, UiAttrExpr attr) {
        // easiest way to construct internal dependency
        // is to just build some ast.  We resolved down to a string of module name, includes=expr
        // now, build:
        // requires = { internal : [ expr ] }
        // and send that to insertModule
        final UiAttrExpr copy = (UiAttrExpr) attr.clone();
        copy.setName(new NameExpr("requires"));

        JsonPairExpr synth = new JsonPairExpr("internal", copy.getExpression());
        makeSynthetic(synth);
        JsonContainerExpr ctr = new JsonContainerExpr(false, Collections.singletonList(synth));
        copy.setExpression(ctr);
        insertModuleRequires(platform, metadata, copy, In1.receiver(module));

        // HMMM... this entire insertion is kinda obviated by a later search through all platforms for each module...

    }

    default void makeSynthetic(JsonPairExpr synth) {
        synth.addExtra(X_Namespace.KEY_SYNTHETIC, true);
    }
    default boolean isSynthetic(Expression e) {
        return Boolean.TRUE.equals(e.getExtra(X_Namespace.KEY_SYNTHETIC));
    }
    default void insertModuleRequires(String platform, DefaultSchemaMetadata metadata, UiAttrExpr attr, In1<In1<SchemaModule>> moduleSource) {
        final Expression toRequire = attr.getExpression();
        final Pointer<String> platValue = Pointer.pointerTo(platform);
        final Pointer<String> modValue = Pointer.pointer();
        final Out1<PlatformModule> keyBuilder = () -> new PlatformModule(platValue.out1(), modValue.out1());
        // A replacing platform replays its predecessor's requirements. Keep the
        // original scope on the stored expression, separate from the consumer.
        final In2<Expression, PlatformModule> storeInternal = (value, declaration) -> {
            final Expression stored = (Expression) value.clone();
            if (declaration != null && !isSynthetic(value)) {
                stored.addExtra(INTERNAL_DECLARATION, declaration);
            }
            metadata.getDepsInternal().get(keyBuilder.out1()).add(stored);
        };
        final In1<SchemaModule> insertModule = mod -> {
            modValue.in(mod.getName());
            ComposableXapiVisitor<Object> vis = whenMissingFail(XapiSchemaParser.class, () -> "Illegal contents for a require=... attribute");

            // Reusable handler for ALL requires expressions (platform-level + module-level).
            // This ensures we always use the same visitor logic for pair.getKeyString().
            vis.withJsonContainerRecurse(In2.ignoreAll())
                    .withJsonPairTerminal((pair, context) -> {
                        final PlatformModule declaration = (PlatformModule) context;
                        switch (pair.getKeyString()) {
                            case "unknown":
                            case "project": {
                                metadata.getDepsProject()
                                        .get(keyBuilder.out1())
                                        .add(clonePairForStorage(pair));
                                break;
                            }
                            case "internal": {
                                storeInternal.in(pair, declaration);
                                break;
                            }
                            case "external": {
                                metadata.getDepsExternal()
                                        .get(keyBuilder.out1())
                                        .add(clonePairForStorage(pair));
                                break;
                            }
                            case "platform":
                                // expect map-only children
                                ComposableXapiVisitor<Object> descender = whenMissingFail(XapiSchemaParser.class)
                                        .withJsonMapOnly((json, ignore) -> {
                                            for (JsonPairExpr childPair : json.getPairs()) {
                                                try (Do.Closeable lease = platValue.borrow(childPair.getKeyString())) {
                                                    childPair.getValueExpr().accept(vis, null);
                                                }
                                            }
                                            // do not recurse, we sent the children to main visitor (vis) already.
                                            return false;
                                        });
                                pair.getValueExpr().accept(descender, null);
                                return;
                            case "module":
                                // platform / module is handled like: platform { gwt: { module : { api : [ ... ] } } }
                                // expect map-only children
                                descender = whenMissingFail(XapiSchemaParser.class)
                                        .withJsonMapOnly((json, ignore) -> {
                                            for (JsonPairExpr childPair : json.getPairs()) {
                                                try (Do.Closeable lease = modValue.borrow(childPair.getKeyString())) {
                                                    childPair.getValueExpr().accept(vis, declaration == null ? null :
                                                            declaration.edit(null, childPair.getKeyString()));
                                                }
                                            }
                                            // do not recurse, we sent the children to main visitor (vis) already.
                                            return false;
                                        });
                                pair.getValueExpr().accept(descender, null);
                                return;
                            default:
                                try {
                                    Integer.parseInt(pair.getKeyString());
                                    storeInternal.in(pair.getValueExpr(), declaration);
                                } catch (NumberFormatException failed) {
                                    throw new UnsupportedOperationException(pair.getKeyString() + " is not a valid requires = {} key");
                                }
                        }
                    });

            // First: apply platform-level requires to this module.
            // IMPORTANT: Also apply requires across a replace= chain (main -> impl -> sample, etc).
            // The replacement chain is *not* inheritance; it is a platform relationship.
            applyPlatformRequiresChain(metadata, platValue.out1(), vis);

            // Replay the local attribute with the same owner. Synthetic includes keep their own scope.
            if (toRequire != null) {
                toRequire.accept(vis, new PlatformModule(platform, null));
            }
        };
        moduleSource.in(insertModule);
    }

    /**
     * Store the whole JsonPairExpr (key + value + annotations), not just its value,
     * so that later extraction sees @transitive(...) and friends.
     *
     * We clone to avoid reparenting AST nodes across merged platform/module expressions.
     */
    default Expression clonePairForStorage(final JsonPairExpr pair) {
        if (pair == null) {
            return null;
        }
        // JsonPairExpr is an Expression and implements HasAnnotationExprs, which loadDependencies/extractDependencies understand.
        return (Expression) pair.clone();
    }

    default void applyPlatformRequiresChain(final DefaultSchemaMetadata metadata, final String platformName, final ComposableXapiVisitor<Object> vis) {
        if (metadata == null || platformName == null) {
            return;
        }
        final SetLike<String> seen = X_Jdk.setLinked();
        final ListLike<UiContainerExpr> chain = X_Jdk.list();

        String cur = platformName;
        while (cur != null && seen.addIfMissing(cur)) {
            final UiContainerExpr def = findPlatformDef(metadata, cur);
            if (def == null) {
                break;
            }
            chain.add(def);

            // Follow replace/replaces to predecessor platform
            String next = null;
            final Maybe<UiAttrExpr> replace = def.getAttribute("replace").isPresent() ? def.getAttribute("replace") : def.getAttribute("replaces");
            if (replace.isPresent()) {
                try {
                    next = replace.get().getString(false, true);
                } catch (Throwable ignored) {
                    next = null;
                }
            }
            cur = next;
        }

        // Avoid applying the exact same platform object twice (identity-based).
        final SetLike<UiContainerExpr> applied = X_Jdk.setHashIdentity();

        for (int i = chain.size(); i-- > 0; ) {
            final UiContainerExpr platformDef = chain.get(i);
            if (!applied.addIfMissing(platformDef)) {
                continue;
            }
            final PlatformModule declaration = new PlatformModule(platformDef.getName(), null);
            platformDef.getAttribute("requires")
                    .mapIfPresent(UiAttrExpr::getExpression)
                    .readIfPresent(expr -> {
                        if (expr != null) {
                            expr.accept(vis, declaration);
                        }
                    });

            platformDef.getAttribute("require")
                    .mapIfPresent(UiAttrExpr::getExpression)
                    .readIfPresent(expr -> {
                        if (expr != null) {
                            expr.accept(vis, declaration);
                        }
                    });
        }
    }



    default void extractModuleForPlatform(final String platformName, final DefaultSchemaMetadata metadata, UiAttrExpr uiAttrExpr, final boolean platformPublished) {
        addModules(metadata, uiAttrExpr.getExpression(), mod->{
            if (platformPublished && !mod.hasAttribute("published")) {
                mod.addAttribute("published", BooleanLiteralExpr.boolLiteral(true));
            }
            final Maybe<UiAttrExpr> forPlatform = mod.getAttribute("forPlatform");
            if (!forPlatform.isPresent()) {
                mod.addAttribute("forPlatform", StringLiteralExpr.stringLiteral(platformName));
            } else {
                // A module nested under one platform must not route its unqualified
                // requires/buildKind declarations to a different platform.
                final ComposableXapiVisitor<Object> visitor = whenMissingFail(XapiSchemaParser.class);
                visitor.nameOrStringOrType(declared -> {
                    if (!platformName.equals(declared)) {
                        throw new IllegalArgumentException("Module " + mod.getName() + " under " + platformName
                                + ".modules declares conflicting forPlatform " + declared);
                    }
                });
                forPlatform.get().getExpression().accept(visitor, null);
            }
        });
    }

    default SchemaProperties getProperties() {
        return InternalGradleCache.buildOnce(getView(), X_Namespace.KEY_SCHEMA_PROPERTIES_ID, missing-> SchemaProperties.getInstance());
    }

    default void publishChildren(SchemaProject project, SchemaPlatform platform, Set<String> once) {
        String include = platform.getReplace();
        if (X_String.isNotEmpty(include)) {
            if (once.add(include)) {
                final SchemaPlatform toInclude = project.getPlatform(include);
                if (!toInclude.isPublished()) {
                    toInclude.setPublished(true);
                    publishChildren(project, toInclude, once);
                }
            }
        }
    }
    default void publishChildrenSource(SchemaProject project, SchemaPlatform platform, Set<String> once) {
        String include = platform.getReplace();
        if (X_String.isNotEmpty(include)) {
            if (once.add(include)) {
                final SchemaPlatform toInclude = project.getPlatform(include);
                if (!toInclude.isSourcePublished()) {
                    toInclude.setSourcePublished(true);
                    publishChildrenSource(project, toInclude, once);
                }
            }
        }
    }

    default SchemaPlatform insertPlatform(SchemaProject project, DefaultSchemaMetadata metadata, SchemaPlatform platform, UiContainerExpr source) {
        return project.addPlatform(platform);
    }

    default void loadExternals(SchemaProject project, DefaultSchemaMetadata metadata) {
        final ListLike<UiContainerExpr> externals = metadata.getExternal();
        if (externals == null) {
            return;
        }
        for (UiContainerExpr external : externals) {
            switch (external.getName()) {
                case "preload":
                    // A preload element is special, we will prepare download-to-local-repo tasks for this dependency.
                    // TODO: actually handle preloads
                    continue;
            }

        }

    }

}

