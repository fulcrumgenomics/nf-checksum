package com.fulcrumgenomics.nextflow.plugin

import nextflow.config.spec.ConfigOption
import nextflow.config.spec.ConfigScope
import nextflow.config.spec.ScopeName
import nextflow.script.dsl.Description

@ScopeName('checksum')
@Description('The `checksum` scope configures nf-checksum, which verifies reference data just before the first task that needs it.')
class ChecksumConfig implements ConfigScope {

    static final String DEFAULT_SCHEMA = 'nextflow_schema.json'

    @ConfigOption
    @Description('Verify reference data (default: `true`).')
    final boolean enabled

    @ConfigOption
    @Description('The expected checksum of the file or directory each pipeline parameter points to, by parameter name.')
    final Map<String, Object> params

    @ConfigOption
    @Description('The expected checksum of each file or directory, by path.')
    final Map<String, Object> files

    @ConfigOption(types=[String, List])
    @Description('One or more checksum files, such as `SHA256SUMS`, whose entries are relative to the checksum file.')
    final List<String> manifests

    @ConfigOption(types=[String, Boolean])
    @Description('The parameter schema to read `checksum` properties from, or `false` for none (default: `nextflow_schema.json` in the project directory, when there is one).')
    final Object schema

    @ConfigOption(types=[String, Boolean])
    @Description('Whether path parameters in the schema without a checksum cause a warning (`warn`), stop the run (`error`) or are ignored (`false`) (default: `warn`).')
    final String unlisted

    @ConfigOption
    @Description('Also check the references that only cached tasks used (default: `false`).')
    final boolean checkCached

    @ConfigOption
    @Description('Where to write a tab-separated report of every configured reference (default: no report).')
    final String report

    @ConfigOption
    @Description('On AWS Batch without Fusion, stream S3 objects through the checksum program instead of copying them to disk (default: `true`).')
    final boolean stream

    ChecksumConfig() {
        this([:])
    }

    ChecksumConfig(Map opts) {
        this.enabled = flag(opts, 'enabled')
        this.params = flatten(checksums(opts, 'params', 'parameter names'))
        this.files = checksums(opts, 'files', 'paths').collectEntries { path, spec -> [path.toString(), spec] }
        this.manifests = locations(opts)
        this.schema = opts.schema == null ? DEFAULT_SCHEMA : opts.schema
        this.unlisted = unlisted(opts)
        this.checkCached = flag(opts, 'checkCached', false)
        this.report = opts.report?.toString()
        this.stream = flag(opts, 'stream')
    }

    private static boolean flag(Map opts, String name, boolean unset = true) {
        final value = (opts[name] == null ? unset : opts[name]).toString()
        if (!(value in ['true', 'false'])) {
            throw new ChecksumException("The setting checksum.${name} must be true or false, but it is: ${value}")
        }
        value == 'true'
    }

    private static String unlisted(Map opts) {
        final value = opts.unlisted == null ? 'warn' : opts.unlisted.toString()
        if (!(value in ['warn', 'error', 'false'])) {
            throw new ChecksumException("The setting checksum.unlisted must be 'warn', 'error' or false, but it is: ${value}")
        }
        value
    }

    private static Map checksums(Map opts, String name, String keys) {
        final value = opts[name] == null ? [:] : opts[name]
        if (!(value instanceof Map)) {
            throw new ChecksumException("The setting checksum.${name} must be a map of ${keys} to checksums, but it is: ${value}")
        }
        value
    }

    private static List<String> locations(Map opts) {
        final value = opts.containsKey('manifests') ? opts.manifests : []
        final locations = value instanceof Collection ? value : [value]
        if (locations.any { it == null || it == '' || it instanceof Map }) {
            throw new ChecksumException("The setting checksum.manifests must be one or more paths of checksum files, but it is: ${value}")
        }
        locations*.toString()
    }

    private static Map<String, Object> flatten(Map nested, String prefix = '') {
        nested.collectEntries { key, value ->
            value instanceof Map ? flatten(value, "${prefix}${key}.") : [("${prefix}${key}".toString()): value]
        }
    }
}
