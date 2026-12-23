package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import nextflow.Session
import nextflow.SysEnv
import nextflow.file.FileHelper
import nextflow.file.FileHolder
import nextflow.file.FilePatternSplitter
import nextflow.file.LogicalDataPath

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

/** Every file with an expected digest, found by its own path or by the path of any directory above it. */
@Slf4j(category = 'nextflow.checksum')
@CompileStatic
class References {

    private static final Map<Session, References> STARTED = new WeakHashMap<>()
    private static final Map<Session, Map<Path, Digest>> ANSWERS = new WeakHashMap<>()
    private static final Set<Session> SETTLED = Collections.newSetFromMap(new WeakHashMap<Session, Boolean>())

    private final Map<String, Reference> byKey = new LinkedHashMap<>()
    private final Map<String, Set<Reference>> byLocation = new HashMap<>()
    private final Map<String, String> settings = new HashMap<>()
    private final Set<String> covered = new HashSet<>()
    final List<String> warnings = []

    /** Collect the references from the config and the schema, where the config wins for a parameter that is in both. */
    static References load(ChecksumConfig config, Map params, Path projectDir, boolean needsFiles = true, boolean needsParams = true) {
        final references = new References()
        final schema = ParameterSchema.read(config, params, projectDir)
        schema?.unread?.each { references.warnings << "The parameter schema refers to '${it}', which cannot be read here, so a checksum in it is ignored".toString() }
        final declared = schema?.names ?: Collections.<String> emptySet()
        final specs = (schema?.checksums ?: [:]) + config.params
        specs.each { name, spec ->
            final value = paramValue(params, name, needsParams ? declared : specs.keySet())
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
            references.add(located(source) { toPath(value, name) }, spec.toString(), source, needsFiles)
        }
        config.files.each { file, spec ->
            if (isOff(spec)) {
                references.skip(file, 'files')
                return
            }
            if (!spec) {
                final hint = SysEnv.get('NXF_SYNTAX_PARSER') == 'v1' ? ". With NXF_SYNTAX_PARSER=v1, Nextflow loses it if the path has a variable in it, unless the path is written as (\"...\".toString())" : ''
                throw new ChecksumException("The checksum for ${file} is not set; give its checksum, or false to skip the check${hint}")
            }
            final path = pathOf(file)
            if (needsFiles && !Files.exists(path)) {
                throw new ChecksumException("There is a checksum for ${file}, but there is no such file")
            }
            references.add(path, spec.toString(), 'files', needsFiles)
        }
        config.manifests.each { location ->
            final path = pathOf(location).toAbsolutePath()
            final sums = SumsFile.read(path)
            final files = sums.entries.collectEntries { file, digest -> [listed(path.parent, file), digest] } as Map<Path, Digest>
            if (needsFiles) {
                requireAll(path, files.keySet())
            }
            files.each { file, digest -> references.add(file, digest, path.toUriString()) }
        }
        references
    }

    /** The references that the check uses, read once the script has run, since it may change parameters and files. */
    static synchronized References start(Session session) {
        final references = read(session, true)
        ANSWERS.remove(session)?.each { path, answer -> confirm(path, answer, references.expected(path)) }
        STARTED[session] = references
        references
    }

    /** The script has run, but nothing is checked, so read the references only if the pipeline asks about them. */
    static synchronized void settle(Session session) {
        SETTLED.add(session)
        if (ANSWERS.containsKey(session)) {
            start(session)
        }
    }

    /** The digest that a file is expected to have, or null, which has to stay true until the script has run. */
    static synchronized Digest expected(Session session, Path path) {
        if (STARTED.containsKey(session) || session in SETTLED) {
            return (STARTED[session] ?: start(session)).expected(path)
        }
        final digest = read(session, false).expected(path)
        final answers = ANSWERS.computeIfAbsent(session) { new HashMap<Path, Digest>() }
        if (answers.containsKey(path)) {
            confirm(path, answers[path], digest)
        }
        answers[path] = digest
        digest
    }

    private static void confirm(Path path, Digest before, Digest now) {
        if (before != now) {
            throw new ChecksumException("A parameter or a file with checksums changed after the pipeline called expectedChecksum for ${path.toUriString()}, which gave ${before ?: 'no checksum'} and would now give ${now ?: 'no checksum'}; call it after the change")
        }
    }

    /** While the script runs, it may still have to set a parameter or to fetch a file. */
    private static References read(Session session, boolean hasRun) {
        final config = new ChecksumConfig((session.config.checksum ?: [:]) as Map)
        load(config, session.params.toPlainMap(), session.baseDir, hasRun && config.enabled && !session.stubRun, hasRun)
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

    /** The digest that the check expects of this one file, or null when it expects none. */
    Digest expected(Path given) {
        final path = unambiguous(given, 'expectedChecksum')
        final used = usedBy([new FileHolder(path)])
        final own = used.findAll { locations(it.path).intersect(locations(path)) }
        if (used && !own) {
            throw new ChecksumException("expectedChecksum needs one file, but it was given a directory that has checksums for files in it: ${path.toUriString()}")
        }
        final longest = own.max { it.expected.hex.length() }
        final other = own.find { it.expected != longest.expected && it.expected.algorithm == longest.expected.algorithm }
        if (other != null) {
            throw new ChecksumException("Two different checksums for ${path.toUriString()}: ${longest.expected} from ${longest.setting} and ${other.expected} from ${other.setting}")
        }
        longest?.expected
    }

    /** What a user changes to expect another checksum for the parameter that gives this reference, if there is one. */
    String settingFor(Reference reference) {
        settings[reference.source.tokenize(' ').first()]
    }

    void add(Path path, String spec, String source, boolean needsFiles = true) {
        if (Digest.isDigest(spec)) {
            if (needsFiles && path.fileSystem == FileSystems.default && Files.isDirectory(path)) {
                throw new ChecksumException("One checksum cannot cover the directory ${path.toUriString()}; give a checksum file that lists its files (${source})")
            }
            add(path, located(source) { Digest.parse(spec) }, source)
            return
        }
        final sums = located(source) { SumsFile.read(pathOf(spec)) }
        final isAbsentDirectory = !needsFiles && !Files.exists(path) && !sums.lists(path.fileName.toString())
        if (Files.isDirectory(path) || isAbsentDirectory) {
            covered.addAll(locations(path))
            sums.entries.each { file, digest ->
                final entry = listed(path, file)
                if (!canonical(entry).startsWith("${canonical(path)}/")) {
                    throw new ChecksumException("The checksum file ${sums.name} lists ${file}, which is not in ${path.toUriString()} (${source})")
                }
                add(entry, digest, "${source} (${sums.name})")
            }
            if (needsFiles) {
                located(source) { requireAll(pathOf(spec).toAbsolutePath(), sums.entries.keySet().collect { listed(path, it) }) }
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

    private static void requireAll(Path sums, Collection<Path> files) {
        final missing = files.toList().parallelStream().filter { Path file -> !Files.exists(file) }.toList()
        if (missing) {
            final more = missing.size() > 1 ? " (and ${missing.size() - 1} more)" : ''
            throw new ChecksumException("The checksum file ${sums.toUriString()} lists ${missing.first().toUriString()}, but there is no such file${more}")
        }
    }

    void add(Path given, Digest expected, String source) {
        final path = unambiguous(given, source)
        covered.addAll(source.startsWith('params.') ? locations(path) : locations(path).collectMany { location -> lineage(location) })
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
        if (value instanceof Collection) {
            value.findAll().each { skip(it, source) }
            return
        }
        final isText = value instanceof CharSequence
        final path = value instanceof Path ? value : isText && !isRemote(value) ? pathOf(value) : null
        final reference = path == null ? new Reference(isText ? value.toString() : '', source, Reference.Status.SKIPPED) : new Reference(path, null, source, Reference.Status.SKIPPED)
        byKey["${reference.uri} skipped by ${source}".toString()] = reference
        if (source == 'files') {
            covered.addAll(path == null ? [withoutEndSlash(reference.uri)] : locations(path))
        }
    }

    /** Warn or fail, as the config asks, about the path parameters in the schema that have a value but no checksum. */
    void reportUnlisted(ChecksumConfig config, Map params, Path projectDir) {
        final isError = config.unlisted == 'error'
        final schema = config.unlisted == 'false' ? null : ParameterSchema.read(config, params, projectDir)
        if (isError && schema == null) {
            throw new ChecksumException("The setting checksum.unlisted needs a parameter schema, but ${config.schema == false ? 'checksum.schema is false' : "there is none at ${projectDir?.toUriString()}/${config.schema}"}")
        }
        if (isError && schema.unread) {
            throw new ChecksumException("The setting checksum.unlisted needs the whole parameter schema, but it refers to '${schema.unread.first()}', which cannot be read here")
        }
        final unlisted = schema == null ? [:] : unlisted(schema, config)
        if (unlisted && isError) {
            final lines = unlisted.collect { name, values -> "  params.${name}: ${values.collect { it instanceof Path ? it.toUriString() : it }.join(', ')}" }
            throw new ChecksumException("Path parameters without a checksum, so their files may be used without a check:\n${lines.join('\n')}\nGive each its checksum in checksum.params or in a file of checksum.manifests, or set it to false in checksum.params to skip the check")
        }
        if (unlisted) {
            log.warn "No checksum for these path parameters: ${unlisted.keySet().join(', ')}"
        }
    }

    private Map<String, Set<Object>> unlisted(ParameterSchema schema, ChecksumConfig config) {
        final given = schema.checksums.keySet() + config.params.keySet()
        final values = new LinkedHashMap<String, Set<Object>>()
        schema.paths.findAll { !it.groups.any { group -> group in given } }.each { declared ->
            final all = declared.value instanceof Collection ? (Collection) declared.value : [declared.value]
            values.computeIfAbsent(declared.name) { new LinkedHashSet<Object>() }.addAll(all.findAll { it && !isCovered(it) })
        }
        values.findAll { name, missing -> missing }
    }

    /** Whether a value is a covered path, which never needs the file system of a remote one that no covered path is on. */
    private boolean isCovered(Object value) {
        if (isRemote(value)) {
            if (withoutEndSlash(value.toString()) in covered) {
                return true
            }
            if (!covered.any { it.startsWith("${FileHelper.getUrlProtocol(value.toString())}://") }) {
                return false
            }
        }
        try {
            locations(unambiguous(pathOf(value), 'checksum.unlisted')).any { it in covered }
        }
        catch (Exception e) {
            log.debug("Could not read a parameter as a path: ${value}", e)
            false
        }
    }

    private static boolean isRemote(Object value) {
        !(FileHelper.getUrlProtocol(value.toString()) in [null, 'file'])
    }

    private static String withoutEndSlash(String uri) {
        uri.replaceAll('/+$', '')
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
        path.fileSystem == FileSystems.default ? path.toAbsolutePath().normalize().toString() : withoutEndSlash(path.toUriString())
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

    /** The path as Nextflow's `file()` and the inputs of a task have it. */
    static Path pathOf(Object value) {
        final path = value instanceof Path ? value : FileHelper.asPath(value.toString())
        if (path instanceof LogicalDataPath) {
            return path.toTargetPath()
        }
        final root = path.absolute ? null : FileHelper.fileRootDir()
        if (root != null && value instanceof Path) {
            throw new ChecksumException("The path ${path} could be two different files, because NXF_FILE_ROOT is set; give its full path")
        }
        root == null ? path : root.resolve(path.toString())
    }

    private static Object paramValue(Map params, String name, Set<String> declared) {
        final found = valuesAt(params, name)
        if (!found && !(name in declared)) {
            throw new ChecksumException("There is a checksum for the parameter '${name}', but the pipeline has no such parameter")
        }
        found ? found.first() : null
    }

    /** The value of a nested parameter if there is one, where a name may have dots in it and a list gives its own list of values. */
    private static List<Object> valuesAt(Object node, String name) {
        if (node instanceof Collection) {
            final values = ((Collection) node).collectMany { valuesAt(it, name) }
            return values ? [(Object) values] : []
        }
        if (!(node instanceof Map)) {
            return []
        }
        final map = (Map) node
        if (map.containsKey(name)) {
            return [map.get(name)]
        }
        map.keySet()*.toString().findAll { name.startsWith("${it}.") }.findResult([]) { String key -> valuesAt(map.get(key), name.substring(key.length() + 1)) ?: null }
    }

    /** The path that a value stands for, or null when it is not exactly one. */
    static Path onePath(Object value) {
        if (value instanceof Path) {
            return pathOf(value)
        }
        if (value instanceof CharSequence && value) {
            final path = pathOf(value)
            if (!FilePatternSplitter.glob().parse(value.toString()).isPattern() || Files.exists(path)) {
                return path
            }
        }
        null
    }

    private static Path toPath(Object value, String name) {
        final path = onePath(value)
        if (path == null) {
            throw new ChecksumException("There is a checksum for the parameter '${name}', but its value is not one path: ${value}")
        }
        path
    }
}
