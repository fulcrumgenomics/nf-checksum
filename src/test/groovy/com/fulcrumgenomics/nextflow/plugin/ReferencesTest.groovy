package com.fulcrumgenomics.nextflow.plugin

import com.sun.net.httpserver.HttpServer
import nextflow.file.FileHelper
import nextflow.SysEnv
import nextflow.file.FileHolder
import nextflow.file.LogicalDataPath
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class ReferencesTest extends Specification {

    static final String A = 'a' * 64
    static final String B = 'b' * 64

    @TempDir
    Path dir

    private Path touch(String name, String text = '') {
        final path = dir.resolve(name)
        Files.createDirectories(path.parent)
        path.text = text
        path
    }

    private References load(Map config, Map params = [:]) {
        final options = new ChecksumConfig(config)
        final references = References.load(options, params, dir)
        references.reportUnlisted(options, params, dir)
        references
    }

    private static List<String> used(References references, Path... inputs) {
        references.usedBy(inputs.collect { new FileHolder(it) })*.name.sort()
    }

    def 'a reference is used by an input that is the file or a directory above it'() {
        given:
            touch('refs/vep/116/info.txt')
            touch('refs/vep2/info.txt')
            final references = load(files: [("${dir}/refs/vep/116/info.txt".toString()): A])
        expect:
            used(references, dir.resolve('refs/vep/116/info.txt')) == ['info.txt']
            used(references, dir.resolve('refs/vep')) == ['info.txt']
            used(references, dir.resolve('refs/vep/../vep/116')) == ['info.txt']
            used(references, dir.resolve('refs/vep2')) == []
            used(references, dir.resolve('refs/ve')) == []
    }

    def 'a reference is found through a symbolic link on either side'() {
        given:
            touch('real/genome.fa')
            Files.createSymbolicLink(dir.resolve('link'), dir.resolve('real'))
        expect:
            used(load(files: [("${dir}/${configured}/genome.fa".toString()): A]), dir.resolve(input).toRealPath()) == ['genome.fa']
        where:
            configured | input
            'link'     | 'real/genome.fa'
            'link'     | 'link'
            'real'     | 'link/genome.fa'
    }

    def 'params are read by name, nested or not, and skipped when unset'() {
        given:
            final params = [genome: touch('genome.fa').toString(), refs: [dbsnp: touch('dbsnp.vcf')], unset: null, off: false]
        expect:
            load([params: [genome: A, refs: [dbsnp: B], unset: A, off: A]], params).all.collectEntries { [it.source, it.expected?.hex] } == ['params.genome': A, 'params.refs.dbsnp': B, 'params.unset': null, 'params.off': null]
    }

    def 'a remote path that is skipped does not need the plugin that reads it'() {
        when:
            final skipped = load([params: [base: false], files: ['s3://bucket/dbsnp.vcf': false]], [base: 's3://bucket/refs/']).all
        then:
            skipped*.uri == ['s3://bucket/refs/', 's3://bucket/dbsnp.vcf']
            skipped*.status*.name().unique() == ['SKIPPED']
            new ChecksumReport(skipped, 'happy_euler').toSummary(false).contains('- s3://bucket/refs/')
    }

    def 'loading references does not report unlisted parameters by itself'() {
        given:
            schema('"ref": {"format": "path"}')
        expect:
            References.load(new ChecksumConfig([unlisted: 'error']), [ref: '/r/genome.fa'], dir).empty
    }

    def 'a checksum for a parameter that does not exist or is not one path is an error'() {
        when:
            load([params: [genome: A]], params)
        then:
            final error = thrown(ChecksumException)
            error.message.contains(reason)
        where:
            params                || reason
            [genom: '/x']         || "no such parameter"
            [genome: ['/x', '/y']] || 'not one path'
    }

    def 'a checksum file applies to each file of a directory and to a single file by name'() {
        given:
            final sums = touch('SHA256SUMS', "${A}  116/info.txt\n${B}  116/17/all_vars.gz\n").toString()
            touch('vep/116/info.txt')
            touch('vep/116/17/all_vars.gz')
            touch('elsewhere/info.txt')
        when:
            final directory = load([params: [vep: sums]], [vep: "${dir}/vep".toString()])
        then:
            directory.all*.uri == ["${dir}/vep/116/info.txt", "${dir}/vep/116/17/all_vars.gz"]*.toString()
            directory.all*.source.unique() == ['params.vep (SHA256SUMS)']
        when:
            final file = load([params: [info: sums]], [info: "${dir}/elsewhere/info.txt".toString()])
        then:
            file.all*.expected*.hex == [A]
    }

    def 'manifests cover the files beside them'() {
        given:
            touch('refs/bwa/genome.bwt')
            final sums = touch('refs/MD5SUMS', "${'c' * 32}  bwa/genome.bwt\n").toString()
        expect:
            load(manifests: manifests(sums)).all*.uri == ["${dir}/refs/bwa/genome.bwt".toString()]
        where:
            manifests << [{ it }, { [it] }]
    }

    def 'a manifest that lists a missing file is an error'() {
        given:
            touch('refs/genome.fa')
            final sums = touch('refs/SHA256SUMS', "${A}  genome.fa\n${entries}").toString()
        when:
            load(manifests: sums)
        then:
            final e = thrown(ChecksumException)
            e.message == "The checksum file ${dir}/refs/SHA256SUMS lists ${reason}".toString().replace('DIR', "${dir}")
        where:
            entries                                  || reason
            "${B}  old/dbsnp.vcf\n"                  || 'DIR/refs/old/dbsnp.vcf, but there is no such file'
            "${B}  old/dbsnp.vcf\n${B}  /old/x.fa\n" || 'DIR/refs/old/dbsnp.vcf, but there is no such file (and 1 more)'
    }

    def 'a parameter with a checksum file has to exist unless the file lists it'() {
        given:
            final sums = touch('SHA256SUMS', "${A}  info.txt\n").toString()
        when:
            load([params: [vep: sums]], [vep: "${dir}/vep".toString()])
        then:
            final e = thrown(ChecksumException)
            e.message == "There is no such file or directory: ${dir}/vep (params.vep)"
    }

    def 'the schema gives checksums unless the config has its own'() {
        given:
            touch('nextflow_schema.json', """{
                "\$defs": {"refs": {"properties": {
                    "genome": {"type": "string", "checksum": "sha256:${A}"},
                    "dbsnp": {"type": "string", "checksum": "${A}"},
                    "vep": {"type": "string", "checksum": "assets/SHA256SUMS"},
                    "other": {"type": "string"},
                    "nested": {"type": "object", "properties": {"bed": {"checksum": "${B}"}}}
                }}},
                "properties": {"top": {"checksum": "${B}"}}
            }""")
            touch('assets/SHA256SUMS', "${B}  info.txt\n")
            touch('vep/info.txt')
            final params = [genome: '/r/genome.fa', dbsnp: '/r/dbsnp.vcf', vep: "${dir}/vep".toString(), other: '/r/o', nested: [bed: '/r/n.bed'], top: '/r/t']
        expect:
            load([params: [genome: B, dbsnp: false]], params).all.collectEntries { [it.name, it.expected?.hex] } == ['genome.fa': B, 'dbsnp.vcf': null, 'info.txt': B, 'n.bed': B, t: B]
            load([schema: false], params).empty
    }

    def 'a checksum is found in every part of the schema that applies to a parameter'() {
        given:
            touch('nextflow_schema.json', schema.replace('SUM', "\"checksum\": \"${A}\""))
            final genome = touch('genome.fa').toString()
        expect:
            load([:], [genome: genome, refs: [genome: genome]]).all.collectEntries { [it.source, it.expected?.hex] } == [(source): A]
        where:
            schema                                                                                                               || source
            '{"properties": {"genome": {SUM}}}'                                                                                  || 'params.genome'
            '{"definitions": {"io": {"properties": {"genome": {SUM}}}}}'                                                         || 'params.genome'
            '{"$defs": {"io": {"properties": {"genome": {SUM}}}}, "allOf": [{"$ref": "#/$defs/io"}]}'                            || 'params.genome'
            '{"$defs": {"a/b": {"properties": {"genome": {SUM}}}}, "allOf": [{"$ref": "#/%24defs/a~1b"}]}'                       || 'params.genome'
            '{"allOf": [{"properties": {"genome": {SUM}}}]}'                                                                     || 'params.genome'
            '{"anyOf": [{"oneOf": [{"properties": {"genome": {SUM}}}]}]}'                                                        || 'params.genome'
            '{"if": {}, "then": {"properties": {"genome": {SUM}}}}'                                                              || 'params.genome'
            '{"if": {}, "else": {"properties": {"genome": {SUM}}}}'                                                              || 'params.genome'
            '{"dependentSchemas": {"refs": {"properties": {"genome": {SUM}}}}}'                                                  || 'params.genome'
            '{"$defs": {"hg38": {SUM}}, "properties": {"genome": {"$ref": "#/$defs/hg38"}}}'                                     || 'params.genome'
            '{"properties": {"genome": {"allOf": [{SUM}]}}}'                                                                     || 'params.genome'
            '{"$defs": {"refs": {"properties": {"genome": {SUM}}}}, "properties": {"refs": {"$ref": "#/$defs/refs"}}}'           || 'params.refs.genome'
            '{"properties": {"refs": {"patternProperties": {"^gen": {SUM}}}}}'                                                   || 'params.refs.genome'
            '{"properties": {"refs": {"properties": {"bed": {}}, "additionalProperties": {SUM}}}}'                               || 'params.refs.genome'
            '{"$defs": {"n": {"properties": {"genome": {SUM}, "refs": {"$ref": "#/$defs/n"}}}}, "properties": {"refs": {"$ref": "#/$defs/n"}}}' || 'params.refs.genome'
    }

    def 'a schema part that cannot be read is reported, since a checksum in it would be ignored'() {
        given:
            touch('nextflow_schema.json', "{\"properties\": {\"genome\": {\"\$ref\": \"${ref}\"}}}")
        expect:
            load([:], [genome: '/r/genome.fa']).warnings == ["The parameter schema refers to '${ref}', which cannot be read here, so a checksum in it is ignored".toString()]
        where:
            ref << ['other.json#/genome', '#/$defs/nope', '#anchor']
    }

    def 'a checksum in the schema that cannot apply is an error'() {
        given:
            touch('nextflow_schema.json', schema)
        when:
            load([:], [genome: '/r/genome.fa', beds: ['/r/a.bed'], sets: [[bed: '/r/a.bed']]])
        then:
            final e = thrown(ChecksumException)
            e.message.startsWith(reason)
        where:
            schema                                                                                                              || reason
            '{"properties": {"beds": {"items": {"checksum": false}}}}'                                                          || "The checksum of 'beds' in the parameter schema is for the files of a list"
            '{"properties": {"sets": {"items": {"properties": {"bed": {"checksum": "' + A + '"}}}}}}'                           || "The checksum of 'sets.bed' in the parameter schema is for the files of a list"
            '{"allOf": [{"properties": {"genome": {"checksum": "' + A + '"}}}, {"properties": {"genome": {"checksum": false}}}]}' || "The parameter 'genome' has two different checksums in the parameter schema"
            '["genome"]'                                                                                                        || 'The parameter schema is not a JSON object'
    }

    def 'a parameter that only the schema has is not set, whether its checksum is in the schema or the config'() {
        given:
            touch('nextflow_schema.json', '{"properties": {"genome": {"checksum": "' + A + '"}, "outdir": {}}}')
        expect:
            load([params: [outdir: false]], [:]).all.collectEntries { [it.source, it.status.name()] } == ['params.genome': 'NOT_SET', 'params.outdir': 'NOT_SET']
    }

    def 'a relative path is found where nextflow finds it'() {
        given:
            final genome = touch('root/refs/genome.fa')
            touch('root/refs/genome.sha256', "${A}  genome.fa\n")
            SysEnv.push([NXF_FILE_ROOT: "${dir}/root".toString()])
        expect:
            load(config, params).all*.path == [genome]
        cleanup:
            SysEnv.pop()
        where:
            config                                          | params
            [params: [genome: A]]                           | [genome: 'refs/genome.fa']
            [params: [genome: 'refs/genome.sha256']]        | [genome: 'refs/genome.fa']
            [files: ['refs/genome.fa': A]]                  | [:]
            [manifests: 'refs/genome.sha256']               | [:]
    }

    def 'a relative path object could be in the file root or the launch folder, so it is refused'() {
        given:
            touch('nextflow_schema.json', '{"properties": {"genome": {"format": "file-path"}}}')
            SysEnv.push([NXF_FILE_ROOT: "${dir}/root".toString()])
        when:
            load([params: [genome: A]], [genome: Path.of('refs/genome.fa')])
        then:
            final e = thrown(ChecksumException)
            e.message == 'The path refs/genome.fa could be two different files, because NXF_FILE_ROOT is set; give its full path (params.genome)'
        when:
            load([unlisted: 'error'], [genome: Path.of('refs/genome.fa')])
        then:
            final unlisted = thrown(ChecksumException)
            unlisted.message.contains('  params.genome: refs/genome.fa')
        and:
            load([params: [genome: false]], [genome: Path.of('refs/genome.fa')]).all*.name == ['genome.fa']
        cleanup:
            SysEnv.pop()
    }

    def 'a schema that refers to itself ends, whatever the value is'() {
        given:
            touch('nextflow_schema.json', '{"$defs": {"paths": {"anyOf": [{"type": "string", "format": "file-path", "checksum": "' + A + '"}, {"type": "array", "items": {"$ref": "#/$defs/paths"}}]}}, "properties": {"genome": {"$ref": "#/$defs/paths"}}}')
        expect:
            load([:], [genome: '/r/genome.fa']).all*.expected*.hex == [A]
        when:
            load([:], [genome: ['/r/genome.fa', ['/r/other.fa']]])
        then:
            final e = thrown(ChecksumException)
            e.message.startsWith("The checksum of 'genome' in the parameter schema is for the files of a list")
    }

    def 'a name with dots in it is found, whether its checksum is in the schema or the config'() {
        given:
            touch('nextflow_schema.json', '{"properties": {"genomes": {"additionalProperties": {"properties": {"fasta": {"format": "path"' + inSchema + '}}}}}}')
            final genomes = ['GRCh38': [bed: '/r/38.bed'], 'GRCh38.p14': [fasta: '/r/p14.fa'], 'a.b': [[fasta: '/r/x.fa'], [fasta: '/r/y.fa']], 'c.d': '/r/cd.fa']
        expect:
            load([params: params], [genomes: genomes]).all.findAll { it.uri }.collectEntries { [it.uri, it.expected?.hex] } == found
        where:
            inSchema                     | params                                            || found
            ''                           | [genomes: ['GRCh38.p14': [fasta: A]]]             || ['/r/p14.fa': A]
            ''                           | ['genomes.GRCh38.p14.fasta': A]                   || ['/r/p14.fa': A]
            ', "checksum": false'        | [genomes: ['GRCh38.p14': [fasta: A]]]             || ['/r/p14.fa': A, '/r/x.fa': null, '/r/y.fa': null]
            ''                           | [genomes: ['a.b': [fasta: false]]]                || ['/r/x.fa': null, '/r/y.fa': null]
            ''                           | [genomes: ['c.d': A]]                             || ['/r/cd.fa': A]
    }

    def 'a checksum that the older parser loses comes with advice'() {
        given:
            SysEnv.push([NXF_SYNTAX_PARSER: parser])
        when:
            load([files: ['/r/genome.fa': null]], [:])
        then:
            final e = thrown(ChecksumException)
            e.message.startsWith('The checksum for /r/genome.fa is not set; give its checksum, or false to skip the check')
            e.message.contains('.toString()') == (parser == 'v1')
        cleanup:
            SysEnv.pop()
        where:
            parser << ['v1', 'v2']
    }

    def 'a setting for one group says nothing about another whose name only starts the same'() {
        given:
            touch('nextflow_schema.json', '{"properties": {"genomes": {"additionalProperties": {"properties": {"fasta": {"format": "path"}}}}}}')
            final genomes = [GRCh38: [fasta: '/r/38.fa'], 'GRCh38.p14': [fasta: '/r/p14.fa']]
        when:
            load([unlisted: 'error', params: [genomes: [GRCh38: false]]], [genomes: genomes])
        then:
            final e = thrown(ChecksumException)
            e.message.contains('  params.genomes.GRCh38.p14.fasta: /r/p14.fa\n')
            !e.message.contains('/r/38.fa')
        when:
            load([unlisted: 'error', params: [genomes: false]], [genomes: genomes])
        then:
            noExceptionThrown()
    }

    def 'a reference in the schema that is no valid address cannot be read, which only matters to a strict run'() {
        given:
            touch('nextflow_schema.json', '{"allOf": [{"$ref": "#/$defs/100%"}], "properties": {"genome": {"checksum": "' + A + '"}}}')
        expect:
            load([:], [genome: '/r/genome.fa']).all*.expected*.hex == [A]
        when:
            load([unlisted: 'error'], [genome: '/r/genome.fa'])
        then:
            final e = thrown(ChecksumException)
            e.message.contains("it refers to '#/\$defs/100%', which cannot be read here")
    }

    def 'a group of parameters is never ignored because the schema does not combine it'() {
        given:
            touch('nextflow_schema.json', schema.replace('GROUP', "{\"properties\": {\"genome\": {\"checksum\": \"${A}\"}}}"))
        expect:
            load([:], [genome: '/r/genome.fa', refs: [:]]).all.collectEntries { [it.source, it.expected?.hex] } == [(source): expected]
        where:
            schema                                                                                                         || source               | expected
            '{"$defs": {"g": {"$defs": {"h": GROUP}}}}'                                                                    || 'params.genome'      | A
            '{"$defs": {"g": GROUP}, "if": {"$ref": "#/$defs/g"}}'                                                         || 'params.genome'      | A
            '{"$defs": {"g": GROUP}, "not": {"$ref": "#/$defs/g"}}'                                                        || 'params.genome'      | A
            '{"$defs": {"a": {"$ref": "#/$defs/b"}, "b": {"allOf": [{"$ref": "#/$defs/a"}, GROUP]}}}'                       || 'params.genome'      | A
            '{"if": GROUP}'                                                                                                || 'params.genome'      | A
            '{"$defs": {"g": GROUP, "h": {"properties": {"refs": {"$ref": "#/$defs/g"}}}}}'                                || 'params.refs.genome' | null
            '{"dependencies": {"refs": GROUP}}'                                                                            || 'params.genome'      | A
            '{"$defs": {"g": GROUP}, "properties": {"refs": {"$ref": "#/$defs/g"}}}'                                       || 'params.refs.genome' | null
    }

    def 'a lineage path is the file that it stands for, as in the inputs of a task'() {
        given:
            final genome = touch('genome.fa')
            final lineage = Stub(Path, additionalInterfaces: [LogicalDataPath]) { toTargetPath() >> genome }
        expect:
            used(load([params: [genome: A]], [genome: lineage]), genome) == ['genome.fa']
    }

    def 'a schema that is missing is an error only when it was asked for'() {
        expect:
            load([:]).empty
        when:
            load([schema: 'other_schema.json'])
        then:
            final error = thrown(ChecksumException)
            error.message.startsWith('The parameter schema does not exist')
    }

    def 'one file may be configured twice only with one checksum'() {
        given:
            final path = touch('genome.fa').toString()
        expect:
            load([params: [genome: A], files: [(path): A]], [genome: path]).all.size() == 1
        when:
            load([params: [genome: A], files: [(path): B]], [genome: path])
        then:
            final error = thrown(ChecksumException)
            error.message.startsWith("Two different checksums for ${path}")
    }

    def 'an unreadable checksum file or an invalid digest is an error that says where it is configured'() {
        when:
            load([params: [genome: spec]], [genome: '/r/genome.fa'])
        then:
            final error = thrown(ChecksumException)
            error.message.contains(reason)
            error.message.endsWith('(params.genome)')
        where:
            spec                  || reason
            '/missing/SHA256SUMS' || 'Could not read the checksum file /missing/SHA256SUMS'
            'sha256:abc'          || 'Not a valid sha256 checksum'
    }

    def 'a user is told which setting changes the checksum of a parameter'() {
        given:
            final genome = Files.write(dir.resolve('hinted.fa'), 'ACGT'.bytes)
        expect:
            final references = load([params: [genome: 'a' * 64]], [genome: genome.toString()] + others)
            references.settingFor(references.all.first()) == setting
        where:
            others                                                    || setting
            [:]                                                       || 'checksum.params.genome'
            [genome_checksum: 'a' * 64]                               || '--genome_checksum'
            [genomeChecksum: 'a' * 64, 'genome-checksum': 'a' * 64]   || '--genomeChecksum'
            [genome_checksum: 'a' * 64, copy: 'a' * 64]               || 'checksum.params.genome'
    }

    def 'a reference without a parameter has no setting to suggest'() {
        given:
            final genome = Files.write(dir.resolve('unhinted.fa'), 'ACGT'.bytes)
            final references = load([files: [(genome.toString()): 'a' * 64]])
        expect:
            references.settingFor(references.all.first()) == null
    }

    def 'an input is matched to the file that its path really is'() {
        given:
            final good = touch('releases/refs/genome.fa', 'good')
            final other = touch('site/refs/genome.fa', 'other')
            Files.createDirectories(dir.resolve('releases/v2'))
            Files.createSymbolicLink(dir.resolve('site/current'), Path.of('../releases/v2'))
            final input = dir.resolve('site/current/../refs/genome.fa')
        expect:
            used(load(files: [(good.toString()): A]), input) == ['genome.fa']
            used(load(files: [(other.toString()): A]), input) == []
    }

    def 'entries of a remote checksum file may start with a dot or a parent directory'() {
        given:
            def sums = "${A}  ./genome.fa\n${B}  ../other/./dbsnp.vcf\n".bytes
            def server = HttpServer.create(new InetSocketAddress(InetAddress.loopbackAddress, 0), 0)
            server.createContext('/refs/SHA256SUMS') { exchange ->
                exchange.sendResponseHeaders(200, sums.length)
                exchange.responseBody.withCloseable { it.write(sums) }
            }
            server.start()
            def root = "http://${server.address.hostString}:${server.address.port}"
            ['/refs/genome.fa', '/other/dbsnp.vcf'].each { file -> server.createContext(file) { it.sendResponseHeaders(200, -1); it.close() } }
        when:
            def references = load(manifests: "${root}/refs/SHA256SUMS".toString())
        then:
            used(references, FileHelper.asPath("${root}/refs/genome.fa".toString())) == ['genome.fa']
            used(references, FileHelper.asPath("${root}/other/dbsnp.vcf".toString())) == ['dbsnp.vcf']
        cleanup:
            server.stop(0)
    }

    def 'the schema may point to a remote checksum file'() {
        given:
            def sums = "${A}  genome.fa\n".bytes
            def server = HttpServer.create(new InetSocketAddress(InetAddress.loopbackAddress, 0), 0)
            server.createContext('/SHA256SUMS') { exchange ->
                exchange.sendResponseHeaders(200, sums.length)
                exchange.responseBody.withCloseable { it.write(sums) }
            }
            server.start()
            touch('nextflow_schema.json', """{"properties": {"genome": {"checksum": "http://${server.address.hostString}:${server.address.port}/SHA256SUMS"}}}""")
        expect:
            load([:], [genome: touch('genome.fa').toString()]).all*.expected*.hex == [A]
        cleanup:
            server.stop(0)
    }

    def 'a checksum file for a directory may only list files in it'() {
        given:
            touch('vep/info.txt')
            final sums = touch('SHA256SUMS', "${A}  ${entry}\n")
        when:
            load([params: [vep: sums.toString()]], [vep: "${dir}/vep".toString()])
        then:
            final e = thrown(ChecksumException)
            e.message.contains("which is not in ${dir}/vep")
        where:
            entry << ['/old/refs/vep/info.txt', '../info.txt', 'sub/../../info.txt']
    }

    def 'checksums of different algorithms for one file are all used'() {
        given:
            final genome = touch('genome.fa')
            final references = load([params: [genome: A], files: [(genome.toString()): 'c' * 32]], [genome: genome.toString()])
        expect:
            references.usedBy([new FileHolder(genome)])*.expected*.algorithm.sort() == ['md5', 'sha256']
    }

    def 'a schema checksum that is not text is a mistake'() {
        given:
            touch('nextflow_schema.json', '{"properties": {"genome": {"checksum": ["' + A + '"]}}}')
        when:
            load([:], [genome: touch('genome.fa').toString()])
        then:
            thrown(ChecksumException)
    }

    private void schema(String properties) {
        touch('nextflow_schema.json', """{"properties": {${properties}}}""")
    }

    private String unlisted(Map config, Map params) {
        try {
            load([unlisted: 'error'] + config, params)
            null
        }
        catch (ChecksumException e) {
            e.message
        }
    }

    def 'every path parameter without a checksum is in one message'() {
        given:
            touch('nextflow_schema.json', """{
                "\$defs": {"refs": {"properties": {
                    "genome": {"type": "string", "format": "file-path"},
                    "dbsnp": {"type": "string", "format": "file-path"},
                    "nested": {"type": "object", "properties": {"bed": {"format": "path"}}}
                }}},
                "definitions": {"old": {"properties": {"vep": {"format": "directory-path"}}}},
                "properties": {"reads": {"format": "file-path-pattern"}, "aligner": {"type": "string"}, "docs": {"format": "uri"}}
            }""")
            final genome = touch('genome.fa')
            final params = [genome: genome.toString(), dbsnp: Path.of('/r/dbsnp.vcf'), nested: [bed: 'refs/n.bed'], vep: '/r/vep', reads: '/r/*.fq', aligner: 'bwa', docs: 'https://x/y']
        expect:
            unlisted([params: [genome: A]], params) == """\
                Path parameters without a checksum, so their files may be used without a check:
                  params.reads: /r/*.fq
                  params.dbsnp: /r/dbsnp.vcf
                  params.nested.bed: refs/n.bed
                  params.vep: /r/vep
                Give each its checksum in checksum.params or in a file of checksum.manifests, or set it to false in checksum.params to skip the check""".stripIndent()
            load([unlisted: 'warn'], params).empty
            load([:], params).empty
    }

    def 'a path parameter is listed by its own checksum or by one for its file or a file in its directory'() {
        given:
            schema("\"ref\": {\"format\": \"path\"${property}}")
            touch('refs/vep/info.txt')
            touch('refs/vep/other.txt')
            touch('refs/SHA256SUMS', "${A}  vep/info.txt\n")
            Files.createSymbolicLink(dir.resolve('link'), dir.resolve('refs'))
        expect:
            (unlisted(config(dir), [ref: "${dir}/${value}".toString()]) == null) == listed
        where:
            property                     | config                                                  | value               || listed
            ''                           | { [:] }                                                 | 'refs/vep/info.txt' || false
            ", \"checksum\": \"${A}\"" | { [:] }                                                 | 'refs/vep/info.txt' || true
            ', "checksum": false'        | { [:] }                                                 | 'refs/vep/info.txt' || true
            ''                           | { [params: [ref: A]] }                                  | 'refs/vep/info.txt' || true
            ''                           | { [params: [ref: false]] }                              | 'refs/vep/*.txt'    || true
            ''                           | { [params: [ref: 'false']] }                            | 'refs/vep'          || true
            ''                           | { [files: [("${it}/refs/vep/info.txt".toString()): A]] } | 'refs/vep/info.txt' || true
            ''                           | { [files: [("${it}/refs/vep/info.txt".toString()): A]] } | 'link/vep/info.txt' || true
            ''                           | { [files: [("${it}/refs/vep/info.txt".toString()): A]] } | 'refs/vep/'         || true
            ''                           | { [files: [("${it}/refs/vep/info.txt".toString()): A]] } | 'refs/vep/other.txt' || false
            ''                           | { [files: [("${it}/refs/vep/info.txt".toString()): A]] } | 'refs/vep/*.txt'    || false
            ''                           | { [manifests: "${it}/refs/SHA256SUMS"] }                | 'refs/vep'          || true
            ''                           | { [manifests: "${it}/refs/SHA256SUMS"] }                | 'refs/vep/other.txt' || false
            ''                           | { [files: [("${it}/refs/vep".toString()): false]] }     | 'link/vep'          || true
            ''                           | { [files: [("${it}/refs/vep".toString()): false]] }     | 'refs/vep/info.txt' || false
    }

    def 'the checksum of one parameter covers another only if both are the same file'() {
        given:
            schema('"genome": {"format": "path"}, "other": {"format": "path"}')
        expect:
            (unlisted([params: [genome: checksum]], [genome: '/r/genome.fa', other: other]) == null) == listed
        where:
            checksum | other           || listed
            A        | '/r/genome.fa'  || true
            A        | '/r'            || false
            false    | '/r/genome.fa'  || false
    }

    def 'a checksum by path covers a directory even if a parameter gives the same one'() {
        given:
            schema('"refs": {"format": "directory-path"}')
            final genome = touch('refs/genome.fa').toString()
        expect:
            unlisted([params: [genome: A], files: [(genome): A]], [genome: genome, refs: "${dir}/refs".toString()]) == null
    }

    def 'a nested path parameter is listed by its nested checksum'() {
        given:
            schema('"refs": {"properties": {"bed": {"format": "path"}, "vcf": {"format": "path"}}}')
        expect:
            unlisted([params: [refs: [bed: false]]], [refs: [bed: '/r/n.bed', vcf: '/r/n.vcf']]).contains('check:\n  params.refs.vcf: /r/n.vcf\nGive')
    }

    def 'a path parameter without a value is not reported'() {
        given:
            schema('"ref": {"format": "path"}, "nested": {"properties": {"ref": {"format": "path"}}}')
        expect:
            unlisted([:], params) == null
        where:
            params << [[:], [ref: null], [ref: ''], [ref: false], [nested: null], [nested: 'text'], [nested: [ref: null]]]
    }

    def 'each path of a list without a checksum is reported'() {
        given:
            schema('"refs": {"type": "array", "items": {"type": "string", "format": "file-path"}}')
            final files = ['a', 'b', 'c'].collect { touch(it).toString() }
        expect:
            unlisted([files: [(files[0]): A]], [refs: files]).contains("  params.refs: ${files[1]}, ${files[2]}\n")
            unlisted([files: files.collectEntries { [it, A] }], [refs: files]) == null
            unlisted([params: [refs: false]], [refs: files]) == null
    }

    def 'a parameter that may be a path is reported'() {
        given:
            schema("\"ref\": {\"${keyword}\": [{\"type\": \"null\"}, {\"type\": \"string\", \"format\": \"file-path\"}]}")
        expect:
            unlisted([:], [ref: '/r/genome.fa']).contains('params.ref: /r/genome.fa')
        where:
            keyword << ['anyOf', 'oneOf', 'allOf']
    }

    def 'a value that cannot be a path is reported, not an error of its own'() {
        given:
            schema('"ref": {"format": "path"}')
        expect:
            unlisted([:], [ref: value]).contains("params.ref: ${value}")
        where:
            value << [' /r/genome.fa', 'nope://x/genome.fa', 's3://bucket/genome.fa', true]
    }

    def 'a remote path is matched without a request for it'() {
        given:
            def requests = Collections.synchronizedList([])
            def server = HttpServer.create(new InetSocketAddress(InetAddress.loopbackAddress, 0), 0)
            server.createContext('/') { exchange ->
                requests << exchange.requestURI.path
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            server.start()
            def root = "http://${server.address.hostString}:${server.address.port}"
            schema('"genome": {"format": "path"}, "refs": {"format": "path"}, "dbsnp": {"format": "path"}')
        when:
            def message = unlisted([files: [("${root}/refs/genome.fa".toString()): A]], [genome: "${root}/refs/genome.fa", refs: "${root}/refs/", dbsnp: "${root}/dbsnp.vcf"])
        then:
            message.contains("  params.dbsnp: ${root}/dbsnp.vcf\nGive")
            !message.contains('params.genome')
            !message.contains('params.refs')
            requests == ['/refs/genome.fa']
        cleanup:
            server.stop(0)
    }

    def 'finding unlisted parameters without a schema is an error'() {
        when:
            load([unlisted: 'error'] + config)
        then:
            final error = thrown(ChecksumException)
            error.message == "The setting checksum.unlisted needs a parameter schema, but ${reason}".toString().replace('DIR', "${dir}")
        where:
            config          || reason
            [:]             || 'there is none at DIR/nextflow_schema.json'
            [schema: false] || 'checksum.schema is false'
    }

    def 'a path parameter is found in every part of the schema that applies to it'() {
        given:
            touch('nextflow_schema.json', schema.replace('PATH', '"format": "file-path"'))
        expect:
            unlisted([:], [genome: '/r/genome.fa', refs: [bed: '/r/a.bed'], sets: [[fasta: '/r/x.fa', name: 'x'], [fasta: '/r/y.fa']]])?.readLines()?.getAt(1) == missing
        where:
            schema                                                                                                    || missing
            '{"properties": {"genome": {}}}'                                                                          || null
            '{"properties": {"genome": {"type": "array", "items": {PATH}}}}'                                          || '  params.genome: /r/genome.fa'
            '{"properties": {"refs": {"unevaluatedProperties": {PATH}}}}'                                             || '  params.refs.bed: /r/a.bed'
            '{"properties": {"sets": {"contains": {"properties": {"fasta": {PATH}}}}}}'                               || '  params.sets.fasta: /r/x.fa, /r/y.fa'
            '{"properties": {"sets": {"additionalItems": {"properties": {"fasta": {PATH}}}}}}'                        || '  params.sets.fasta: /r/x.fa, /r/y.fa'
            '{"properties": {"sets": {"unevaluatedItems": {"properties": {"fasta": {PATH}}}}}}'                       || '  params.sets.fasta: /r/x.fa, /r/y.fa'
            '{"properties": {"genome": {PATH, "schema": "assets/schema_input.json"}}}'                                || null
            '{"$defs": {"f": {PATH}}, "properties": {"genome": {"$ref": "#/$defs/f"}}}'                               || '  params.genome: /r/genome.fa'
            '{"allOf": [{"properties": {"genome": {PATH}}}]}'                                                         || '  params.genome: /r/genome.fa'
            '{"$defs": {"g": {"properties": {"bed": {PATH}}}}, "properties": {"refs": {"$ref": "#/$defs/g"}}}'        || '  params.refs.bed: /r/a.bed'
            '{"properties": {"refs": {"additionalProperties": {PATH}}}}'                                              || '  params.refs.bed: /r/a.bed'
            '{"properties": {"sets": {"items": {"properties": {"fasta": {PATH}}}}}}'                                  || '  params.sets.fasta: /r/x.fa, /r/y.fa'
            '{"$defs": {"s": {"properties": {"fasta": {PATH}}}}, "properties": {"sets": {"items": {"$ref": "#/$defs/s"}}}}' || '  params.sets.fasta: /r/x.fa, /r/y.fa'
            '{"properties": {"sets": {"prefixItems": [{}, {"properties": {"fasta": {PATH}}}]}}}'                      || '  params.sets.fasta: /r/y.fa'
    }

    def 'a checksum of false for a group or a list accepts every path in it'() {
        given:
            schema('"refs": {"properties": {"bed": {"format": "path"}}}, "sets": {"items": {"properties": {"fasta": {"format": "path"}}}}')
            final params = [refs: [bed: '/r/a.bed'], sets: [[fasta: '/r/x.fa']]]
        expect:
            unlisted([params: [sets: false]], params).contains('check:\n  params.refs.bed: /r/a.bed\nGive')
            unlisted([params: [sets: false, 'refs.bed': false]], params) == null
            unlisted([params: [sets: [fasta: false], refs: false]], params) == null
            load([params: [sets: [fasta: false]]], params).all*.uri == ['/r/x.fa']
    }

    def 'a schema that cannot be read whole cannot find every unlisted parameter'() {
        given:
            schema('"ref": {"$ref": "other.json"}')
        expect:
            unlisted([:], [ref: '/r/genome.fa']) == "The setting checksum.unlisted needs the whole parameter schema, but it refers to 'other.json', which cannot be read here"
    }

    def 'a path that could be two files is not covered by the checksum of one of them'() {
        given:
            schema('"ref": {"format": "path"}')
            touch('a/genome.fa', 'other')
            final listed = touch('b/genome.fa', 'good')
            Files.createDirectories(dir.resolve('b/sub'))
            Files.createSymbolicLink(dir.resolve('a/link'), Path.of('../b/sub'))
        expect:
            unlisted([files: [(listed.toString()): A]], [ref: "${dir}/a/link/../genome.fa"]).contains("  params.ref: ${dir}/a/link/../genome.fa")
    }

    def 'a path is accepted however its text is written, without the plugin that a remote one needs'() {
        given:
            schema('"ref": {"format": "path"}')
            touch('genome.fa')
        expect:
            unlisted([files: [(file.replace('DIR', "${dir}")): checksum]], [ref: ref.replace('DIR', "${dir}")]) == null
        where:
            file                | checksum | ref
            'DIR/genome.fa'     | A        | 'file://DIR/genome.fa'
            's3://bucket/refs'  | false    | 's3://bucket/refs/'
            's3://bucket/refs/' | false    | 's3://bucket/refs'
    }

    def 'a directory with a checksum file is covered for every parameter that gives it'() {
        given:
            schema('"vep": {"format": "path"}, "same": {"format": "path"}, "above": {"format": "path"}')
            touch('refs/vep/info.txt')
            touch('vep.sha256', "${A}  info.txt\n")
            final vep = "${dir}/refs/vep".toString()
        expect:
            unlisted([params: [vep: "${dir}/vep.sha256".toString()]], [vep: vep, same: "${vep}/".toString(), above: "${dir}/refs".toString()]).contains("check:\n  params.above: ${dir}/refs\nGive")
    }

    def 'everything that is skipped is in the summary, whatever its value is'() {
        expect:
            load([params: [ref: false]], [ref: value]).all.collect { [it.name, it.status.name()] } == names.collect { [it, 'SKIPPED'] }
        where:
            value                              || names
            ['/r/a.bed', '/r/b.bed']           || ['a.bed', 'b.bed']
            [[fasta: '/r/x.fa'], [name: 'y']]  || ['params.ref']
            [hg38: [fasta: '/r/x.fa']]         || ['params.ref']
            7                                  || ['params.ref']
    }

    def 'a warning about unlisted parameters never stops the run'() {
        given:
            touch(file, '{"properties": {"ref": {"$ref": "other.json"}, "bed": {"format": "path"}}}')
        when:
            load([unlisted: 'warn'], [ref: '/r/genome.fa', bed: '/r/a.bed'])
        then:
            noExceptionThrown()
        where:
            file << ['nextflow_schema.json', 'not_the_schema.json']
    }

    def 'a pattern that java cannot read never hides a parameter or stops the run'() {
        given:
            schema('"refs": {"patternProperties": {"[": {"format": "path"}}}')
        expect:
            unlisted([:], [refs: [bed: '/r/a.bed']]).contains('  params.refs.bed: /r/a.bed')
    }

    def 'the output directory is not a reference'() {
        given:
            schema('"outdir": {"format": "directory-path"}, "ref": {"format": "path"}')
        expect:
            unlisted([:], [outdir: 'results']) == null
            unlisted([:], [outdir: 'results', ref: '/r/genome.fa']).contains('check:\n  params.ref: /r/genome.fa\nGive')
    }

    def 'unlisted parameters cause a warning, an error or nothing'() {
        expect:
            new ChecksumConfig(options).unlisted == unlisted
        where:
            options            || unlisted
            [:]                || 'warn'
            [unlisted: null]   || 'warn'
            [unlisted: 'warn'] || 'warn'
            [unlisted: false]  || 'false'
    }

    def 'unlisted parameters can only cause a warning, an error or nothing'() {
        when:
            new ChecksumConfig([unlisted: value])
        then:
            final error = thrown(ChecksumException)
            error.message == "The setting checksum.unlisted must be 'warn', 'error' or false, but it is: ${value}"
        where:
            value << ['fail', true, '']
    }

    def 'the expected checksum of a file is found however the file is configured'() {
        given:
            final genome = touch('refs/genome.fa')
            touch('refs/vep/info.txt')
            final sums = touch('refs/SHA256SUMS', "${A}  genome.fa\n${A}  vep/info.txt\n")
            final vep = touch('vep.md5', "${'c' * 32}  info.txt\n")
            touch('nextflow_schema.json', """{"properties": {"schema": {"checksum": "${A}"}}}""")
            Files.createSymbolicLink(dir.resolve('link'), dir.resolve('refs'))
            final configs = [
                params: [config: [params: [genome: A]], params: [genome: genome]],
                files: [config: [files: [(genome.toString()): A]], params: [:]],
                manifests: [config: [manifests: sums.toString()], params: [:]],
                schema: [config: [:], params: [schema: genome.toString()]],
                directory: [config: [params: [vep: vep.toString()]], params: [vep: "${dir}/refs/vep"]],
            ]
            final references = configs[configured].with { load([schema: configured == 'schema' ? null : false] + it.config, [schema: null] + it.params) }
        expect:
            references.expected(dir.resolve(file))?.toString() == expected
        where:
            configured  | file                    || expected
            'params'    | 'refs/genome.fa'        || "sha256:${A}"
            'params'    | 'link/genome.fa'        || "sha256:${A}"
            'params'    | 'refs/../refs/genome.fa' || "sha256:${A}"
            'params'    | 'refs/other.fa'         || null
            'files'     | 'refs/genome.fa'        || "sha256:${A}"
            'manifests' | 'refs/vep/info.txt'     || "sha256:${A}"
            'schema'    | 'refs/genome.fa'        || "sha256:${A}"
            'directory' | 'refs/vep/info.txt'     || "md5:${'c' * 32}"
            'directory' | 'refs/vep/other.txt'    || null
            'directory' | 'refs/genome.fa'        || null
    }

    def 'a file with checksums of two algorithms gives the longer one'() {
        given:
            final genome = touch('genome.fa')
        expect:
            load([params: [genome: first], files: [(genome.toString()): second]], [genome: genome]).expected(genome) == new Digest('sha256', A)
        where:
            first    | second
            A        | 'c' * 32
            'c' * 32 | A
    }

    def 'a directory that holds listed files is never given the checksum of one of them'() {
        given:
            final info = touch('vep/116/info.txt')
            touch('empty/other.txt')
            final references = load(files: [(info.toString()): A])
        when:
            references.expected(dir.resolve('vep'))
        then:
            final e = thrown(ChecksumException)
            e.message == "expectedChecksum needs one file, but it was given a directory that has checksums for files in it: ${dir}/vep"
        and:
            references.expected(dir.resolve('empty')) == null
    }

    def 'a skipped file has no expected checksum unless another setting still checks it'() {
        given:
            final genome = touch('genome.fa')
            final skipped = [params: [genome: 'false']]
        expect:
            load(skipped, [genome: genome]).expected(genome) == null
            load(skipped + [files: [(genome.toString()): A]], [genome: genome]).expected(genome).hex == A
    }

    def 'the expected checksum of a path that could be two files is an error'() {
        given:
            final good = touch('releases/refs/genome.fa', 'good')
            touch('site/refs/genome.fa', 'other')
            Files.createDirectories(dir.resolve('releases/v2'))
            Files.createSymbolicLink(dir.resolve('site/current'), Path.of('../releases/v2'))
        when:
            load(files: [(good.toString()): A]).expected(dir.resolve('site/current/../refs/genome.fa'))
        then:
            final e = thrown(ChecksumException)
            e.message.contains("because '..' follows a symbolic link")
    }

    def 'a file with two different checksums through a symbolic link has no one checksum'() {
        given:
            final genome = touch('genome.fa')
            final link = Files.createSymbolicLink(dir.resolve('link.fa'), genome)
        when:
            load(files: [(genome.toString()): A, (link.toString()): B]).expected(link)
        then:
            final e = thrown(ChecksumException)
            e.message == "Two different checksums for ${link}: sha256:${B} from ${link} and sha256:${A} from ${genome}"
    }
}
