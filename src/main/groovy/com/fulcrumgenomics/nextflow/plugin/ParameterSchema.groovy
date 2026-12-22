package com.fulcrumgenomics.nextflow.plugin

import groovy.json.JsonException
import groovy.json.JsonSlurper
import groovy.transform.CompileDynamic
import groovy.transform.CompileStatic
import groovy.transform.Immutable

import java.nio.file.Files
import java.nio.file.Path
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/** The parameters that a JSON schema declares in any of its parts, together with the values that they have. */
@CompileStatic
class ParameterSchema {

    /** One of the definitions of a parameter, or of the elements of one that is a list. */
    @Immutable(knownImmutableClasses = [Object, Map])
    static class Declaration {
        String name
        Map definition
        Object value
        boolean inList
    }

    private static final List<String> PATH_FORMATS = ['file-path', 'directory-path', 'path', 'file-path-pattern']

    private final Map root
    private final Path projectDir
    final List<Declaration> declarations = []
    final Set<String> unread = new LinkedHashSet<>()

    ParameterSchema(Map root, Map params, Path projectDir) {
        this.root = root
        this.projectDir = projectDir
        visit(root, params)
        unusedGroups().each { visit(it, params) }
    }

    /** The schema that the config asks for, or null when it asks for none or when there is no default one. */
    static ParameterSchema read(ChecksumConfig config, Map params, Path projectDir) {
        if (config.schema == false || projectDir == null) {
            return null
        }
        final path = projectDir.resolve(config.schema.toString())
        if (!Files.exists(path)) {
            if (config.schema == ChecksumConfig.DEFAULT_SCHEMA) {
                return null
            }
            throw new ChecksumException("The parameter schema does not exist: ${path.toUriString()}")
        }
        final Object json
        try {
            json = new JsonSlurper().parse(Files.readAllBytes(path))
        }
        catch (JsonException e) {
            throw new ChecksumException("Could not parse the parameter schema ${path.toUriString()}: ${e.message}", e)
        }
        if (!(json instanceof Map)) {
            throw new ChecksumException("The parameter schema is not a JSON object: ${path.toUriString()}")
        }
        new ParameterSchema((Map) json, params, projectDir)
    }

    Set<String> getNames() {
        declarations*.name.toSet()
    }

    /** Every path parameter that could be a reference, unlike a sample sheet, which has a schema of its own, or `outdir`. */
    List<Declaration> getPaths() {
        declarations.findAll { it.definition.format in PATH_FORMATS && !it.definition.containsKey('schema') && it.name != 'outdir' }
    }

    /** The checksum of each parameter that has one, where a file is relative to the project. */
    Map<String, Object> getChecksums() {
        final Map<String, Object> checksums = [:]
        declarations.findAll { it.definition.containsKey('checksum') }.each { declared ->
            final name = declared.name
            final spec = declared.definition.checksum
            if (!(spec instanceof String || spec == false)) {
                throw new ChecksumException("The checksum of '${name}' in the parameter schema must be text or false, but it is: ${spec}")
            }
            if (declared.inList) {
                throw new ChecksumException("The checksum of '${name}' in the parameter schema is for the files of a list; list them in checksum.files, or put false on the list itself")
            }
            if (checksums.containsKey(name) && checksums[name] != spec) {
                throw new ChecksumException("The parameter '${name}' has two different checksums in the parameter schema: ${checksums[name]} and ${spec}")
            }
            checksums[name] = spec
        }
        checksums.collectEntries { name, spec ->
            final text = spec.toString()
            [name, text == 'false' || Digest.isDigest(text) ? spec : projectDir.resolve(text.replace('${projectDir}/', '')).toUriString()]
        }
    }

    @CompileDynamic
    private void visit(Object schema, Object value, String name = '', boolean inList = false, List<Map> above = []) {
        parts(schema).each { part ->
            if (name) {
                declarations << new Declaration(name, part, value, inList)
            }
            if (value == null && above.any { it.is(part) }) {
                return
            }
            final below = above + [part]
            members(part, value).each { key, definition ->
                visit(definition, value instanceof Map && value.containsKey(key) ? value.get(key) : null, name ? "${name}.${key}" : key, inList, below)
            }
            if (part.items != null || part.prefixItems != null) {
                final elements = value instanceof Collection ? value : [value]
                elements.eachWithIndex { element, index ->
                    [part.items, part.prefixItems].each { items -> visit(items instanceof List ? items[index] : items, element, name, true, below) }
                }
            }
        }
    }

    /** The schemas that all apply to the same value: this one, and those that it refers to or combines. */
    @CompileDynamic
    private List<Map> parts(Object schema, List<Map> found = []) {
        if (!(schema instanceof Map) || found.any { it.is(schema) }) {
            return found
        }
        found << schema
        if (schema['$ref'] != null) {
            final target = resolve(schema['$ref'].toString())
            if (target == null) {
                unread << schema['$ref'].toString()
            }
            parts(target, found)
        }
        final others = [schema.allOf, schema.anyOf, schema.oneOf].findAll { it instanceof List }.sum([])
        final dependent = schema.dependentSchemas instanceof Map ? schema.dependentSchemas.values().toList() : []
        [*others, schema.then, schema.else, *dependent].each { parts(it, found) }
        found
    }

    /** The definition of each member that a part has, by name, by pattern or for any other name in the value. */
    @CompileDynamic
    private static List<Tuple2<String, Object>> members(Map part, Object value) {
        final named = part.properties instanceof Map ? part.properties : [:]
        final patterns = part.patternProperties instanceof Map ? part.patternProperties : [:]
        final keys = value instanceof Map ? value.keySet()*.toString() : []
        final matched = patterns.collectMany { pattern, definition -> keys.findAll { matches(it, pattern) }.collect { new Tuple2(it, definition) } }
        final others = keys.findAll { key -> !named.containsKey(key) && !matched.any { it.v1 == key } }.collect { new Tuple2(it, part.additionalProperties) }
        named.collect { name, definition -> new Tuple2(name, definition) } + matched + others
    }

    /** A pattern that Java cannot read matches everything, so that no parameter is missed. */
    private static boolean matches(String key, String pattern) {
        try {
            Pattern.compile(pattern).matcher(key).find()
        }
        catch (PatternSyntaxException e) {
            true
        }
    }

    /** Groups of parameters that the schema defines but forgets to combine. */
    @CompileDynamic
    private List<Map> unusedGroups() {
        final targets = references(root).collect { resolve(it) }
        [root['$defs'], root.definitions].findAll { it instanceof Map }*.values().sum([]).findAll { group -> !targets.any { it.is(group) } }
    }

    @CompileDynamic
    private static Set<String> references(Object node) {
        final Set<String> found = []
        if (node instanceof Map) {
            if (node['$ref'] instanceof String) {
                found << node['$ref']
            }
            node.values().each { found.addAll(references(it)) }
        }
        else if (node instanceof List) {
            node.each { found.addAll(references(it)) }
        }
        found
    }

    private Object resolve(String reference) {
        if (reference != '#' && !reference.startsWith('#/')) {
            return null
        }
        final pointer = URLDecoder.decode(reference.substring(1).replace('+', '%2B'), 'UTF-8')
        pointer.tokenize('/').inject((Object) root) { Object node, String token ->
            final key = token.replace('~1', '/').replace('~0', '~')
            node instanceof Map ? node.get(key) : node instanceof List && key.isInteger() ? ((List) node)[key as int] : null
        }
    }
}
