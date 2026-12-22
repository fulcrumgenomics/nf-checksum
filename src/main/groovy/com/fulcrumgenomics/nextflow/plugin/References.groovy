package com.fulcrumgenomics.nextflow.plugin

import groovy.json.JsonException
import groovy.json.JsonSlurper
import groovy.transform.CompileDynamic
import groovy.transform.CompileStatic
import nextflow.file.FileHelper
import nextflow.file.FileHolder
import nextflow.file.FilePatternSplitter

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

/** Every file with an expected digest, found by its own path or by the path of any directory above it. */
@CompileStatic
class References {

    private final Map<String, Reference> byKey = new LinkedHashMap<>()
    private final Map<String, Set<Reference>> byLocation = new HashMap<>()
    private final Map<String, String> settings = new HashMap<>()

    /** Collect the references from the config and the schema, where the config wins for a parameter that is in both. */
    static References load(ChecksumConfig config, Map params, Path projectDir) {
        final references = new References()
        final specs = schemaSpecs(config, projectDir) + config.params
        specs.each { name, spec ->
            final value = paramValue(params, name)
            final source = "params.${name}".toString()
            if (!value) {
                references.byKey["${source} is not set".toString()] = new Reference(null, null, source, Reference.Status.NOT_SET)
                return
            }
            if (isOff(spec)) {
                references.skip(value, source)
                return
            }
            if (!spec) {
                throw new ChecksumException("The checksum for the parameter '${name}' is not set; give its checksum, or false to skip the check")
            }
            references.settings[source] = optionOrSetting(name, spec.toString(), params)
            references.add(toPath(value, name), spec.toString(), source)
        }
        config.files.each { file, spec ->
            if (isOff(spec)) {
                references.skip(file, 'files')
                return
            }
            if (!spec) {
                throw new ChecksumException("The checksum for ${file} is not set; give its checksum, or false to skip the check")
            }
            final path = FileHelper.asPath(file)
            if (!Files.exists(path)) {
                throw new ChecksumException("There is a checksum for ${file}, but there is no such file")
            }
            references.add(path, spec.toString(), 'files')
        }
        config.manifests.each { location ->
            final path = FileHelper.asPath(location).toAbsolutePath()
            final sums = SumsFile.read(path)
            final files = sums.entries.collectEntries { file, digest -> [listed(path.parent, file), digest] } as Map<Path, Digest>
            final missing = files.keySet().toList().parallelStream().filter { Path file -> !Files.exists(file) }.toList()
            if (missing) {
                final more = missing.size() > 1 ? " (and ${missing.size() - 1} more)" : ''
                throw new ChecksumException("The checksum file ${path.toUriString()} lists ${missing.first().toUriString()}, but there is no such file${more}")
            }
            files.each { file, digest -> references.add(file, digest, path.toUriString()) }
        }
        references
    }

    Collection<Reference> getAll() {
        byKey.values()
    }

    boolean isEmpty() {
        byKey.isEmpty()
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
            sums.entries.each { file, digest ->
                final entry = listed(path, file)
                if (!canonical(entry).startsWith("${canonical(path)}/")) {
                    throw new ChecksumException("The checksum file ${sums.name} lists ${file}, which is not in ${path.toUriString()} (${source})")
                }
                add(entry, digest, "${source} (${sums.name})")
            }
        }
        else {
            final name = path.fileName.toString()
            if (!sums.lists(name) && !Files.exists(path)) {
                throw new ChecksumException("There is no such file or directory: ${path.toUriString()} (${source})")
            }
            add(path, located(source) { sums.forFileName(name) }, "${source} (${sums.name})")
        }
    }

    void add(Path given, Digest expected, String source) {
        final path = unambiguous(given, source)
        final key = "${canonical(path)} ${expected.algorithm}".toString()
        final existing = byKey[key]
        if (existing != null) {
            if (existing.expected != expected) {
                throw new ChecksumException("Two different checksums for ${existing.uri}: ${existing.expected} from ${existing.source} and ${expected} from ${source}")
            }
            return
        }
        final reference = new Reference(path, expected, source)
        byKey[key] = reference
        locations(path).collectMany { location -> lineage(location) }.each { location ->
            byLocation.computeIfAbsent(location, { new LinkedHashSet<Reference>() }).add(reference)
        }
    }

    private void skip(Object value, String source) {
        if (value instanceof Path || value instanceof CharSequence) {
            final reference = new Reference(value instanceof Path ? value : FileHelper.asPath(value.toString()), null, source, Reference.Status.SKIPPED)
            byKey["${reference.uri} skipped by ${source}".toString()] = reference
        }
    }

    /** The file that an entry of a checksum file stands for, where a remote path cannot resolve its own dots. */
    private static Path listed(Path directory, String entry) {
        if (entry.startsWith('/')) {
            return Path.of(entry)
        }
        if (directory.fileSystem == FileSystems.default) {
            return directory.resolve(entry)
        }
        Path path = directory
        entry.tokenize('/').findAll { it != '.' }.each { part -> path = part == '..' ? path.parent : path.resolve(part) }
        path
    }

    /** Nextflow's `file()` reads `link/..` as text but the system follows the link, so refuse a path where they differ. */
    private static Path unambiguous(Path path, String source) {
        if (path.fileSystem != FileSystems.default) {
            return path
        }
        final normal = path.toAbsolutePath().normalize()
        if (normal != path.toAbsolutePath() && (Files.exists(path) || Files.exists(normal)) && !isSameFile(path, normal)) {
            throw new ChecksumException("The path ${path} could be two different files, because '..' follows a symbolic link; write it without '..' (${source})")
        }
        normal
    }

    private static boolean isSameFile(Path left, Path right) {
        Files.exists(left) && Files.exists(right) && Files.isSameFile(left, right)
    }

    private static String canonical(Path path) {
        path.fileSystem == FileSystems.default ? path.toAbsolutePath().normalize().toString() : path.toUriString().replaceAll('/+$', '')
    }

    /** The command line option that holds the checksum when there is exactly one, or else the config setting. */
    private static String optionOrSetting(String name, String spec, Map params) {
        final options = params.findAll { key, value -> key != name && value?.toString() == spec }.keySet()*.toString().unique { it.replace('-', '').toLowerCase() }
        options.size() == 1 ? "--${options.first()}" : "checksum.params.${name}"
    }

    /** The path as given and, for a local file that exists, the path that the system opens for it. */
    private static List<String> locations(Path path) {
        if (path.fileSystem != FileSystems.default || !Files.exists(path)) {
            return [canonical(path)]
        }
        final real = path.toRealPath().toString()
        isSameFile(path, path.toAbsolutePath().normalize()) ? [canonical(path), real].unique() : [real]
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
    private static boolean isOff(Object spec) {
        spec != null && spec.toString() == 'false'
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
            final path = FileHelper.asPath(value.toString())
            if (!FilePatternSplitter.GLOB.parse(value.toString()).isPattern() || Files.exists(path)) {
                return path
            }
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
                [name, isOff(spec) || Digest.isDigest(spec.toString()) ? spec : projectDir.resolve(spec.toString().replace('${projectDir}/', '')).toUriString()]
            }
        }
        catch (JsonException e) {
            throw new ChecksumException("Could not parse the parameter schema ${path.toUriString()}: ${e.message}", e)
        }
    }

    @CompileDynamic
    private static Map<String, Object> schemaProperties(Object schema, String prefix = '') {
        if (!(schema instanceof Map)) {
            return [:]
        }
        final Map<String, Object> specs = [:]
        [schema['$defs'], schema.definitions].findAll { it instanceof Map }.each { groups ->
            groups.values().each { group -> specs.putAll(schemaProperties(group, prefix)) }
        }
        if (schema.properties instanceof Map) {
            schema.properties.each { name, property ->
                if (property instanceof Map && property.containsKey('checksum')) {
                    if (!(property.checksum instanceof String || property.checksum == false)) {
                        throw new ChecksumException("The checksum of '${prefix}${name}' in the parameter schema must be text or false, but it is: ${property.checksum}")
                    }
                    specs[prefix + name] = property.checksum
                }
                specs.putAll(schemaProperties(property, "${prefix}${name}."))
            }
        }
        specs
    }
}
