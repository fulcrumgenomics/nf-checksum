package com.fulcrumgenomics.nextflow.plugin

import groovy.json.JsonException
import groovy.json.JsonSlurper
import groovy.transform.CompileDynamic
import groovy.transform.CompileStatic
import nextflow.file.FileHelper
import nextflow.file.FileHolder

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

/** Every file with an expected digest, found by its own path or by the path of any directory above it. */
@CompileStatic
class References {

    private final Map<String, Reference> byUri = new LinkedHashMap<>()
    private final Map<String, Set<Reference>> byLocation = new HashMap<>()
    private final Map<String, String> settings = new HashMap<>()

    /** Collect the references from the config and the schema, where the config wins for a parameter that is in both. */
    static References load(ChecksumConfig config, Map params, Path projectDir) {
        final references = new References()
        final specs = schemaSpecs(config, projectDir) + config.params
        specs.each { name, spec ->
            final value = paramValue(params, name)
            if (isSet(spec) && value) {
                references.settings["params.${name}".toString()] = optionOrSetting(name, spec.toString(), params)
                references.add(toPath(value, name), spec.toString(), "params.${name}")
            }
        }
        config.files.each { path, spec ->
            if (isSet(spec)) {
                references.add(FileHelper.asPath(path), spec.toString(), 'files')
            }
        }
        config.manifests.each { location ->
            final path = FileHelper.asPath(location).toAbsolutePath()
            final sums = SumsFile.read(path)
            sums.entries.each { file, digest -> references.add(path.resolveSibling(file), digest, path.toUriString()) }
        }
        references
    }

    Collection<Reference> getAll() {
        byUri.values()
    }

    boolean isEmpty() {
        byUri.isEmpty()
    }

    /** The references that these task inputs are, or contain. */
    Set<Reference> usedBy(Collection<FileHolder> inputs) {
        final used = new LinkedHashSet<Reference>()
        inputs.each { FileHolder input ->
            if (input.sourceObj instanceof Path) {
                locations((Path) input.sourceObj).each { location -> used.addAll(byLocation.getOrDefault(location, Collections.<Reference> emptySet())) }
            }
        }
        used
    }

    /** What a user changes to expect another checksum for the parameter that gives this reference, if there is one. */
    String settingFor(Reference reference) {
        settings[reference.source.tokenize(' ').first()]
    }

    void add(Path path, String spec, String source) {
        if (Digest.isDigest(spec)) {
            add(path, located(source) { Digest.parse(spec) }, source)
            return
        }
        final sums = located(source) { SumsFile.read(FileHelper.asPath(spec)) }
        if (Files.isDirectory(path)) {
            sums.entries.each { file, digest -> add(path.resolve(file), digest, "${source} (${sums.name})") }
        }
        else {
            add(path, located(source) { sums.forFileName(path.fileName.toString()) }, "${source} (${sums.name})")
        }
    }

    void add(Path path, Digest expected, String source) {
        final locations = locations(path)
        final existing = byUri[locations.first()]
        if (existing != null) {
            if (existing.expected != expected) {
                throw new ChecksumException("Two different checksums for ${existing.uri}: ${existing.expected} from ${existing.source} and ${expected} from ${source}")
            }
            return
        }
        final reference = new Reference(path, expected, source)
        byUri[locations.first()] = reference
        locations.collectMany { location -> lineage(location) }.each { location ->
            byLocation.computeIfAbsent(location, { new LinkedHashSet<Reference>() }).add(reference)
        }
    }

    /** The command line option that holds the checksum when there is exactly one, or else the config setting. */
    private static String optionOrSetting(String name, String spec, Map params) {
        final options = params.findAll { key, value -> key != name && value?.toString() == spec }.keySet()*.toString().unique { it.replace('-', '').toLowerCase() }
        options.size() == 1 ? "--${options.first()}" : "checksum.params.${name}"
    }

    /** The path as given and, for a local file that exists, the path with its symbolic links resolved. */
    private static List<String> locations(Path path) {
        if (path.fileSystem != FileSystems.default) {
            return [path.toUriString().replaceAll('/+$', '')]
        }
        final absolute = path.toAbsolutePath().normalize()
        final locations = [absolute.toString()]
        if (Files.exists(absolute)) {
            locations << absolute.toRealPath().toString()
        }
        locations.unique()
    }

    private static List<String> lineage(String location) {
        final scheme = location.indexOf('://')
        final root = scheme < 0 ? 0 : scheme + 3
        final lineage = [location]
        for (int slash = location.lastIndexOf('/'); slash > root; slash = location.lastIndexOf('/', slash - 1)) {
            lineage << location.substring(0, slash)
        }
        lineage
    }

    private static <T> T located(String source, Closure<T> body) {
        try {
            body.call()
        }
        catch (ChecksumException e) {
            throw new ChecksumException("${e.message} (${source})", e)
        }
    }

    /** A parameter given as `--checksum false` on the command line is text. */
    private static boolean isSet(Object spec) {
        spec && spec.toString() != 'false'
    }

    private static Object paramValue(Map params, String name) {
        Object value = params
        name.tokenize('.').each { key ->
            if (!(value instanceof Map) || !((Map) value).containsKey(key)) {
                throw new ChecksumException("There is a checksum for the parameter '${name}', but the pipeline has no such parameter")
            }
            value = ((Map) value).get(key)
        }
        value
    }

    private static Path toPath(Object value, String name) {
        if (value instanceof Path) {
            return value
        }
        if (value instanceof CharSequence) {
            return FileHelper.asPath(value.toString())
        }
        throw new ChecksumException("There is a checksum for the parameter '${name}', but its value is not one path: ${value}")
    }

    private static Map<String, Object> schemaSpecs(ChecksumConfig config, Path projectDir) {
        if (config.schema == false || projectDir == null) {
            return [:]
        }
        final path = projectDir.resolve(config.schema.toString())
        if (!Files.exists(path)) {
            if (config.schema == ChecksumConfig.DEFAULT_SCHEMA) {
                return [:]
            }
            throw new ChecksumException("The parameter schema does not exist: ${path.toUriString()}")
        }
        try {
            schemaProperties(new JsonSlurper().parse(Files.readAllBytes(path))).collectEntries { name, spec ->
                [name, Digest.isDigest(spec) ? spec : projectDir.resolve(spec.replace('${projectDir}/', '')).toUriString()]
            }
        }
        catch (JsonException e) {
            throw new ChecksumException("Could not parse the parameter schema ${path.toUriString()}: ${e.message}", e)
        }
    }

    @CompileDynamic
    private static Map<String, String> schemaProperties(Object schema, String prefix = '') {
        if (!(schema instanceof Map)) {
            return [:]
        }
        final Map<String, String> specs = [:]
        [schema['$defs'], schema.definitions].findAll { it instanceof Map }.each { groups ->
            groups.values().each { group -> specs.putAll(schemaProperties(group, prefix)) }
        }
        if (schema.properties instanceof Map) {
            schema.properties.each { name, property ->
                if (property instanceof Map && property.checksum instanceof String) {
                    specs[prefix + name] = property.checksum
                }
                specs.putAll(schemaProperties(property, "${prefix}${name}."))
            }
        }
        specs
    }
}
