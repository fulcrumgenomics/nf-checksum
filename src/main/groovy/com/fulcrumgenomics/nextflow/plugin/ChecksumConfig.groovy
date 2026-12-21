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
        this.enabled = opts.enabled == null ? true : opts.enabled as boolean
        this.params = flatten((opts.params ?: [:]) as Map)
        this.files = ((opts.files ?: [:]) as Map).collectEntries { path, spec -> [path.toString(), spec] }
        this.manifests = (opts.manifests instanceof Collection ? opts.manifests : [opts.manifests]).findAll()*.toString()
        this.schema = opts.schema == null ? DEFAULT_SCHEMA : opts.schema
        this.report = opts.report?.toString()
        this.stream = opts.stream == null ? true : opts.stream as boolean
    }

    private static Map<String, Object> flatten(Map nested, String prefix = '') {
        nested.collectEntries { key, value ->
            value instanceof Map ? flatten(value, "${prefix}${key}.") : [("${prefix}${key}".toString()): value]
        }
    }
}
