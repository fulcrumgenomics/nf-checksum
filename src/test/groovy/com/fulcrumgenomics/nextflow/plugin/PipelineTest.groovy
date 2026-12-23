package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.Immutable
import org.spockframework.runtime.model.parallel.ExecutionMode
import spock.lang.Execution
import spock.lang.Requires
import spock.lang.Specification
import spock.lang.TempDir
import spock.lang.Timeout

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** End-to-end tests that run a small pipeline with the built plugin and a real Nextflow. */
@Execution(ExecutionMode.CONCURRENT)
@Requires({ PipelineTest.nextflowAvailable() })
@Timeout(90)
class PipelineTest extends Specification {

    static final Path RESOURCES = Path.of('src/test/resources').toAbsolutePath()
    static final List<String> AGENT_VARIABLES = ['AGENT', 'CLAUDECODE', 'NXF_AGENT_MODE']
    static final String IGNORE_ERRORS = "process { errorStrategy = 'ignore'\n withName: '.*' { errorStrategy = 'ignore' } }"

    @TempDir
    Path dir

    @Immutable
    static class Result {
        int exit
        boolean hung
        String output
        List<List<String>> tasks

        List<String> names(String process) {
            tasks*.first().findAll { it.startsWith(process) }.sort()
        }

        int count(String process) {
            names(process).size()
        }
    }

    static boolean nextflowAvailable() {
        System.getenv('PATH').split(File.pathSeparator).any { new File(it, 'nextflow').canExecute() }
    }

    static String sha256(String text) {
        MessageDigest.getInstance('SHA-256').digest(text.bytes).encodeHex().toString()
    }

    static String digest(Path path, String algorithm = 'SHA-256') {
        MessageDigest.getInstance(algorithm).digest(path.bytes).encodeHex().toString()
    }

    private Path write(String name, String text) {
        final path = dir.resolve(name)
        Files.createDirectories(path.parent)
        path.text = text
        path
    }

    private Result run(String config, List<String> args = [], Map<String, String> env = [:], Path script = RESOURCES.resolve('pipeline/main.nf')) {
        dir.resolve('nextflow.config').text = """
            plugins { id 'nf-checksum@${System.getProperty('checksum.version')}' }
            trace { enabled = true; overwrite = true; file = 'trace.txt'; fields = 'name,status,submit,start,complete'; raw = true }
            executor.pollInterval = '200ms'
            ${config}
        """.stripIndent()
        final builder = new ProcessBuilder(['nextflow', 'run', script.toString()] + args*.toString()).directory(dir.toFile()).redirectErrorStream(true)
        builder.environment().putAll([
            NXF_VER: System.getenv('NXF_VER') ?: '26.10.0',
            NXF_JAVA_HOME: System.getProperty('java.home'),
            NXF_ANSI_LOG: 'false',
            NXF_OFFLINE: 'true',
            NXF_DISABLE_CHECK_LATEST: 'true',
            NXF_PLUGINS_DIR: System.getProperty('checksum.pluginsDir'),
        ] + env)
        builder.environment().keySet().removeAll(AGENT_VARIABLES)
        final process = builder.start()
        final hung = new AtomicBoolean()
        Thread.startDaemon {
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                hung.set(true)
                process.descendants().each { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }
        final output = process.inputStream.text
        final trace = dir.resolve('trace.txt')
        final tasks = Files.exists(trace) ? trace.readLines().drop(1).unique()*.split('\t')*.toList() : []
        Files.deleteIfExists(trace)
        // Nextflow can list a very short task twice, first as completed and then as submitted.
        final finished = tasks.findAll { it[1] != 'SUBMITTED' }*.first().toSet()
        new Result(process.waitFor(), hung.get(), output, tasks.findAll { it[1] != 'SUBMITTED' || !(it.first() in finished) })
    }

    private String log() {
        dir.resolve('.nextflow.log').text
    }

    private List<Map<String, String>> report() {
        final rows = dir.resolve('checksums.tsv').readLines()*.split('\t', -1)
        rows.drop(1).collect { row -> [rows.first().toList(), row.toList()].transpose().collectEntries() }
    }

    def 'the tests and Nextflow both run on the chosen Java'() {
        when:
            final result = run('checksum.enabled = false', ['--genome', write('genome.fa', 'ACGT')])
        then:
            result.exit == 0
            Runtime.version().feature().toString() == System.getProperty('checksum.testJava')
            dir.resolve('.nextflow.log').text.contains(" ${System.getProperty('java.vm.version')}\n")
    }

    def 'a reference is checked once, holds only the tasks that need it, and is skipped when no task needs it'() {
        given:
            final genome = write('refs/genome.fa', 'ACGT')
            final info = write('refs/vep/116/info.txt', 'info')
        when:
            final result = run("""
                checksum {
                    params { genome = 'sha256:${digest(genome)}' }
                    files = ['${info}': 'md5:${digest(info, 'MD5')}']
                    report = 'checksums.tsv'
                }
                process { withName: 'NF_CHECKSUM' { beforeScript = 'sleep 2' } }
            """, ['--genome', "${genome}", '--annotations', "${dir}/refs/vep", '--annotate', 'false', '--samples', '4'])
        then:
            result.exit == 0
            result.names('NF_CHECKSUM') == ['NF_CHECKSUM (genome.fa)']
            result.count('TRIM') == 4
            result.count('ALIGN') == 4
            result.count('CALL') == 4
            final checked = result.tasks.find { it.first().startsWith('NF_CHECKSUM') }.last() as long
            result.tasks.findAll { it.first().startsWith('ALIGN') }.every { (it[2] as long) >= checked }
            result.tasks.findAll { it.first().startsWith('TRIM') }.every { (it[4] as long) < checked }
            result.output.contains('Reference checksums: 1 verified, 1 not used')
            result.output.contains('✔ genome.fa')
            !result.output.contains('Unrecognized config option')
            !result.output.contains('no process matching')
            report()*.status == ['verified', 'not_used']
            report().first().computed == digest(genome)
            java.time.Duration.between(java.time.Instant.parse(report().first().finished), java.time.Instant.now()).toMinutes() < 5
            Files.exists(Path.of(report().first().work_dir, 'digests.tsv'))
            report()*.run_name.unique() == [log().find(/\[(\w+)\] - revision/) { it[1] }]
            [report().last().finished, report().last().work_dir] == ['', '']
    }

    def 'a mismatch fails the run before any task uses the reference'() {
        given:
            final genome = write('genome.fa', 'ACGT')
        when:
            final result = run("""
                checksum { params { genome = 'sha256:${'0' * 64}' }; report = 'checksums.tsv' }
                ${extra}
            """, ['--genome', "${genome}"])
        then:
            result.exit != 0
            result.count('NF_CHECKSUM') == 1
            result.count('ALIGN') == 0
            !Files.exists(dir.resolve('results'))
            result.output.contains("expected: sha256:${'0' * 64}")
            result.output.contains("computed: sha256:${digest(genome)}")
            result.output.contains('success=false errorMessage=Reference checksum mismatch')
            report()*.status == ['mismatched']
        where:
            extra << ['', IGNORE_ERRORS]
    }

    def 'a check that fails once is repeated, and the tasks that wait for it still run'() {
        when:
            final genome = write('genome.fa', 'ACGT')
            final result = run("""
                checksum { params { genome = 'sha256:${digest(genome)}' }; report = 'checksums.tsv' }
                process { withName: 'NF_CHECKSUM' { beforeScript = { task.attempt == 1 ? 'exit 3' : 'true' } } }
            """, ['--genome', "${genome}"])
        then:
            result.exit == 0
            !result.hung
            result.count('NF_CHECKSUM') == 2
            result.count('ALIGN') == 2
            report()*.status == ['verified']
    }

    def 'a checksum for a parameter that is not set is reported'() {
        when:
            final result = run("params.other = null\nchecksum { params { other = '${'0' * 64}' }; report = 'checksums.tsv' }", ['--genome', "${write('genome.fa', 'ACGT')}"])
        then:
            result.exit == 0
            result.output.contains('Reference checksums: 1 not set')
            result.output.contains('- params.other    its parameter is not set, so nothing was checked')
            report()*.status == ['not_set']
    }

    def 'a shell that prints each command does not fail a check'() {
        when:
            final genome = write('genome.fa', 'ACGT')
            final result = run("checksum.params.genome = '${digest(genome)}'\nprocess.shell = ['/bin/bash', '-euxo', 'pipefail']", ['--genome', "${genome}"])
        then:
            result.exit == 0
            result.output =~ /verified in \d+/
    }

    def 'the error of a task that cannot start after its check is printed'() {
        when:
            final genome = write('genome.fa', 'ACGT')
            final result = run("checksum.params.genome = '${digest(genome)}'\nprocess { withName: 'ALIGN' { time = 'abc' } }", ['--genome', "${genome}"])
        then:
            result.exit != 0
            result.output.contains("Error executing process > 'ALIGN")
            result.output.contains('Not a valid `time` value')
    }

    def 'a report that cannot be written is a warning'() {
        when:
            final genome = write('genome.fa', 'ACGT')
            final result = run("checksum { params { genome = '${digest(genome)}' }; report = 'nope://x/checksums.tsv' }", ['--genome', "${genome}"])
        then:
            result.exit == 0
            result.output.contains('Could not write the checksum report to nope://x/checksums.tsv')
    }

    def 'an error in the script of the pipeline points to that script'() {
        when:
            final script = write('main.nf', 'workflow {\n def missing = null\n missing.size()\n}\n')
            final result = run('', [], [:], script)
        then:
            result.exit != 0
            dir.resolve(result.output.find(/Check script '(.+)' at line: 3/) { it[1] }).toRealPath() == script.toRealPath()
    }

    def 'a check that cannot run fails the run, even when the pipeline ignores errors'() {
        given:
            final genome = write('genome.fa', 'ACGT')
        when:
            final result = run("""
                checksum { params { genome = 'sha256:${digest(genome)}' }; report = 'checksums.tsv' }
                ${IGNORE_ERRORS}
                process { withName: 'NF_CHECKSUM' { beforeScript = 'exit 3' } }
            """, ['--genome', "${genome}"])
        then:
            result.exit != 0
            result.count('NF_CHECKSUM') == 2
            result.count('ALIGN') == 0
            report()*.status == ['failed']
            Files.exists(Path.of(report().first().work_dir, '.command.sh'))
    }

    def 'a file that a checksum file lists but that cannot be read fails the run'() {
        given:
            write('refs/vep/b/info.txt', 'x')
            Files.setPosixFilePermissions(write('refs/vep/b/denied.txt', 'y'), [] as Set)
            final sums = write('SHA256SUMS', "${sha256('x')}  b/info.txt\n${sha256('y')}  b/denied.txt\n")
        when:
            final result = run("checksum.params.annotations = '${sums}'", ['--genome', "${write('genome.fa', 'ACGT')}", '--annotations', "${dir}/refs/vep"])
        then:
            result.exit != 0
            result.count('ANNOTATE') == 0
            result.output.contains("Could not read this reference, so no task that needs it was started:\n  ${dir}/refs/vep/b/denied.txt\n")
            Path.of(result.output.find(/The reason is in (\S+)/) { it[1] }).text.contains("nf-checksum: could not compute the sha256sum of ${dir}/refs/vep/b/denied.txt")
    }

    def 'a checksum that does not fit its directory stops the run before any task'() {
        given:
            write('refs/vep/info.txt', 'x')
            write('SHA256SUMS', "${sha256('x')}  info.txt\n${sha256('y')}  116/info.txt\n")
        when:
            final result = run("checksum.params.annotations = '${spec.replace('DIR', "${dir}")}'", ['--genome', "${write('genome.fa', 'ACGT')}", '--annotations', "${dir}/refs/vep"])
        then:
            result.exit != 0
            result.tasks.empty
            result.output.contains("ERROR ~ ${reason.replace('DIR', "${dir}")}\n")
        where:
            spec             || reason
            'DIR/SHA256SUMS' || 'The checksum file DIR/SHA256SUMS lists DIR/refs/vep/116/info.txt, but there is no such file (params.annotations)'
            '0' * 64         || 'One checksum cannot cover the directory DIR/refs/vep; give a checksum file that lists its files (params.annotations)'
    }

    def 'a resumed run with only cached tasks checks nothing'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final config = "checksum { params { genome = 'sha256:${digest(genome)}' }; report = 'checksums.tsv' }"
        when:
            final first = run(config, ['--genome', "${genome}"])
            final second = run(config, ['--genome', "${genome}", '-resume'])
        then:
            first.exit == 0
            second.exit == 0
            second.count('NF_CHECKSUM') == 0
            second.tasks.every { it[1] == 'CACHED' }
            second.output.contains('Reference checksums: 1 cached')
            report()*.status == ['cached']
    }

    def 'a resumed run checks what only cached tasks used when the config asks for it'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final config = "checksum { params { genome = 'sha256:EXPECTED' }; checkCached = true; report = 'checksums.tsv' }"
        when:
            final first = run(config.replace('EXPECTED', digest(genome)), ['--genome', "${genome}"])
            final second = run(config.replace('EXPECTED', expected ?: digest(genome)), ['--genome', "${genome}", '-resume'])
        then:
            first.exit == 0
            (second.exit == 0) == (status == 'verified')
            !second.hung
            second.count('NF_CHECKSUM') == 1
            second.tasks.findAll { !it.first().startsWith('NF_CHECKSUM') }.every { it[1] == 'CACHED' }
            second.output.contains('so no new task that needs this file was started, but cached tasks have used it:') == (status == 'mismatched')
            report()*.status == [status]
            report()*.computed == [digest(genome)]
        where:
            expected || status
            null     || 'verified'
            '0' * 64 || 'mismatched'
    }

    def 'every check of a resumed run is done even when it has to wait for its turn'() {
        given:
            final genomes = (1..6).collect { write("refs/genome${it}.fa", "ACGT${it}") }
            final script = write('many.nf', 'process USE {\n input: path genome\n script: "true"\n}\nworkflow { USE(channel.fromPath(params.genomes)) }\n')
            final config = "checksum { files = [${genomes.collect { "'${it}': '${digest(it)}'" }.join(', ')}]; checkCached = true; report = 'checksums.tsv' }\nprocess { withName: 'NF_CHECKSUM' { maxForks = 1 } }"
        when:
            final results = [[], ['-resume']].collect { run(config, ['--genomes', "${dir}/refs/*.fa"] + it, [:], script) }
        then:
            results*.exit == [0, 0]
            results*.hung == [false, false]
            results.last().count('NF_CHECKSUM') > 1
            report()*.status == ['verified'] * 6
    }

    def 'a repaired reference of the same size and time is never paired with results from the corrupt one'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final config = "checksum.params.genome = 'sha256:${digest(genome)}'"
            final modified = Files.getLastModifiedTime(genome)
            genome.text = 'ACGG'
            Files.setLastModifiedTime(genome, modified)
        when:
            final corrupt = run(config, ['--genome', "${genome}"])
            genome.text = 'ACGT'
            Files.setLastModifiedTime(genome, modified)
            final repaired = run(config, ['--genome', "${genome}", '-resume'])
        then:
            corrupt.exit != 0
            repaired.exit == 0
            dir.resolve('results/s1.bam').text == 's1\nACGT'
    }

    def 'many held tasks do not block the check when the queue has one slot'() {
        given:
            final genome = write('genome.fa', 'ACGT')
        when:
            final result = run("""
                checksum.params.genome = '${digest(genome)}'
                executor.queueSize = 1
            """, ['--genome', "${genome}", '--samples', '15'])
        then:
            result.exit == 0
            result.count('NF_CHECKSUM') == 1
            result.count('CALL') == 15
    }

    def 'the check runs on the executor of the pipeline'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final state = Files.createDirectories(dir.resolve('slurm'))
        when:
            final result = run("""
                checksum.params.genome = '${digest(genome)}'
                process.executor = 'slurm'
                executor.queueStatInterval = '500ms'
            """, ['--genome', "${genome}"], [PATH: "${RESOURCES}/slurm:${System.getenv('PATH')}".toString(), FAKE_SLURM_STATE: state.toString()])
        then:
            result.exit == 0
            result.count('CALL') == 2
            dir.resolve('.nextflow.log').text.contains('submitted process NF_CHECKSUM (genome.fa) > jobId')
    }

    def 'a checksum file covers the files of a directory in one job'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final files = ["it's a file.txt", 'info.txt', 'other.txt'].collect { write("vep/116/${it}", it) }
            final sums = write('assets/SHA256SUMS', '# VEP cache\n' + files.collect { "${digest(it)}  116/${it.fileName}" }.join('\n'))
        when:
            corrupted.each { files[it].text = 'corrupt' }
            final result = run("""
                checksum { params { annotations = '${sums}' }; report = 'checksums.tsv' }
                process { withName: 'NF_CHECKSUM' { cpus = 2 } }
            """, ['--genome', "${genome}", '--annotations', "${dir}/vep"])
        then:
            (result.exit == 0) == corrupted.empty
            result.names('NF_CHECKSUM') == ['NF_CHECKSUM (3 files from params.annotations (SHA256SUMS))']
            result.count('ANNOTATE') == (corrupted.empty ? 2 : 0)
            report()*.status == statuses
        where:
            corrupted || statuses
            []        || ['verified', 'verified', 'verified']
            [1]       || ['verified', 'mismatched', 'verified']
    }

    def 'many references are checked by a few jobs, and only so many at once'() {
        given:
            final genomes = (1..30).collect { write("refs/genome${it}.fa", "ACGT${it}") }
            final script = write('many.nf', 'process USE {\n input: path genome\n script: "true"\n}\nworkflow { USE(channel.fromPath(params.genomes)) }\n')
        when:
            final result = run("checksum.files = [${genomes.collect { "'${it}': '${digest(it)}'" }.join(', ')}]\n${extra}", ['--genomes', "${dir}/refs/*.fa"], [:], script)
            final checks = result.tasks.findAll { it.first().startsWith('NF_CHECKSUM') }
            final events = checks.collectMany { [[it[3] as long, 1], [it[4] as long, -1]] }.sort { left, right -> left[0] <=> right[0] ?: left[1] <=> right[1] }
        then:
            result.exit == 0
            result.output.contains('Reference checksums: 30 verified')
            result.count('USE') == 30
            checks.size() <= 2 * atOnce
            events.inject([0, 0]) { sum, event -> [sum[0] + event[1], Math.max(sum[1], sum[0] + event[1])] }[1] <= atOnce
        where:
            extra                                                  || atOnce
            ''                                                     || 4
            "process { withName: 'NF_CHECKSUM' { maxForks = 1 } }" || 1
            "process { withName: 'NF_CHECKSUM' { maxForks = 0 } }" || 30
    }

    def 'manifests, a schema and a symbolic link all find the reference'() {
        given:
            final genome = write('refs/genome.fa', 'ACGT')
            final info = write('refs/vep/116/info.txt', 'info')
            write('refs/SHA256SUMS', "${digest(info)}  vep/116/info.txt\n")
            write('project/nextflow_schema.json', """{"\$defs": {"refs": {"properties": {"genome": {"type": "string", "checksum": "md5:${digest(genome, 'MD5')}"}}}}}""")
            final script = Files.copy(RESOURCES.resolve('pipeline/main.nf'), dir.resolve('project/main.nf'), StandardCopyOption.REPLACE_EXISTING)
            Files.createSymbolicLink(dir.resolve('link'), dir.resolve('refs'))
        when:
            final result = run("checksum { manifests = '${dir}/refs/SHA256SUMS'; report = 'checksums.tsv' }",
                ['--genome', "${dir}/link/genome.fa", '--annotations', "${dir}/link/vep"], [:], script)
        then:
            result.exit == 0
            result.names('NF_CHECKSUM') == ['NF_CHECKSUM (genome.fa)', 'NF_CHECKSUM (info.txt)']
            report().collectEntries { [it.source, it.status] } == ['params.genome': 'verified', ("${dir}/refs/SHA256SUMS".toString()): 'verified']
    }

    def 'an overridden parameter has to match the checksum unless the checksum is overridden too'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final other = write('other.fa', 'TTTT')
        when:
            final result = run("""
                params { genome = '${genome}'; genome_checksum = '${digest(genome)}' }
                checksum.params.genome = params.genome_checksum
            """, ['--genome', "${other}"] + (checksum == null ? [] : ['--genome_checksum', checksum]))
        then:
            (result.exit == 0) == succeeds
            result.count('NF_CHECKSUM') == checks
            result.output.contains('change its checksum too: --genome_checksum') != succeeds
            result.count('ALIGN') == (succeeds ? 2 : 0)
            result.output.contains('other.fa') || succeeds
            result.output.contains('Reference checksums: 1 skipped') == (checksum == 'false')
        where:
            checksum            || succeeds | checks
            null                || false    | 1
            sha256('TTTT')      || true     | 1
            'false'             || true     | 0
    }

    def 'a mistake in the settings stops the run before any task'() {
        when:
            final result = run("checksum { ${setting} }", ['--genome', "${write('genome.fa', 'ACGT')}"])
        then:
            result.exit != 0
            result.tasks.empty
            result.output.contains("ERROR ~ ${reason}")
        where:
            setting                                   || reason
            "params { genom = '${'0' * 64}' }"        || "There is a checksum for the parameter 'genom', but the pipeline has no such parameter"
            "params { genome = '/missing/MD5SUMS' }"  || 'Could not read the checksum file /missing/MD5SUMS'
            "files = ['nope://x/y': '${'0' * 64}']"   || 'Could not verify reference checksums'
            "files = ['/missing.fa': '${'0' * 64}']"  || 'There is a checksum for /missing.fa, but there is no such file'
            "files = '/refs/SHA256SUMS'"              || 'The setting checksum.files must be a map'
            "params = '${'0' * 64}'"                  || 'The setting checksum.params must be a map'
            "params { genome = null }"                || "The checksum for the parameter 'genome' is not set"
            "enabled = 'maybe'"                       || 'The setting checksum.enabled must be true or false'
            "unlisted = 'maybe'"                      || "The setting checksum.unlisted must be 'warn', 'error' or false"
            "checkCached = 'maybe'"                   || 'The setting checksum.checkCached must be true or false'
            "unlisted = 'error'"                      || 'The setting checksum.unlisted needs a parameter schema'
    }

    def 'nothing is checked in a stub run or when disabled'() {
        when:
            final result = run("checksum { enabled = ${enabled}; params { genome = '${'0' * 64}' } }", ['--genome', "${write('genome.fa', 'ACGT')}"] + args)
        then:
            result.exit == 0
            result.count('NF_CHECKSUM') == 0
            result.count('CALL') == 2
            result.output.contains('checksum.enabled is false') == !enabled
        where:
            enabled | args
            true    | ['-stub-run']
            false   | []
    }

    private Path projectWithSchema() {
        write('project/nextflow_schema.json', '{"$defs": {"refs": {"properties": {"genome": {"format": "file-path"}, "annotations": {"format": "directory-path"}, "other": {"format": "path"}, "absent": {"format": "path"}}}}}')
        Files.copy(RESOURCES.resolve('pipeline/main.nf'), dir.resolve('project/main.nf'))
    }

    def 'a path parameter without a checksum stops the run before any task'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            write('refs/vep/116/info.txt', 'info')
        when:
            final result = run("checksum { unlisted = 'error'; params { genome = '${digest(genome)}' } }", ['--genome', "${genome}", '--annotations', "${dir}/refs/vep"] + args, [:], projectWithSchema())
        then:
            result.exit != 0
            !result.hung
            result.tasks.empty
            !result.output.contains('Submitted process')
            result.output.contains("ERROR ~ Path parameters without a checksum, so their files may be used without a check:\n  params.annotations: ${dir}/refs/vep\nGive each its checksum in checksum.params or in a file of checksum.manifests, or set it to false in checksum.params to skip the check\n")
            !result.output.contains('params.genome')
        where:
            args << [[], ['-preview']]
    }

    def 'a path parameter without a checksum is one warning in a run that goes on'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            write('refs/vep/116/info.txt', 'info')
        when:
            final result = run("checksum.params.genome = '${digest(genome)}'", ['--genome', "${genome}", '--annotations', "${dir}/refs/vep", '--other', 's3://bucket/other.fa'], [:], projectWithSchema())
        then:
            result.exit == 0
            result.output.count('No checksum for') == 1
            !result.output.contains('undefined parameter')
            result.output.contains('WARN: No checksum for these path parameters: annotations, other\n')
            !result.output.contains('nf-amazon')
            result.output.contains('Reference checksums: 1 verified')
            result.count('ANNOTATE') == 2
    }

    def 'asking for an expected checksum does not report unlisted parameters where nothing is checked'() {
        given:
            write('nextflow_schema.json', '{"properties": {"genome": {"format": "file-path"}, "dbsnp": {"format": "file-path"}}}')
            final genome = write('genome.fa', 'ACGT')
            final script = write('main.nf', """\
                params.genome = null
                params.dbsnp = null
                include { expectedChecksum } from 'plugin/nf-checksum'
                workflow {
                    println "genome=\${expectedChecksum(params.genome)?.digest}"
                }
                """.stripIndent())
        when:
            final result = run("checksum { ${settings}; params { genome = '${digest(genome)}' } }", ['--genome', "${genome}", '--dbsnp', '/r/dbsnp.vcf', *arguments], [:], script)
        then:
            result.output.contains("genome=${digest(genome)}") == printed
            result.output.contains('WARN: No checksum for these path parameters: dbsnp\n') == reported
            (result.exit == 0) == printed
        where:
            settings                              | arguments     || printed | reported
            "unlisted = 'error'"                  | ['-stub-run'] || true    | false
            "enabled = false; unlisted = 'error'" | []            || true    | false
            'enabled = true'                      | []            || true    | true
    }

    def 'a path parameter without a checksum is not reported when that is off, in a stub run or when disabled'() {
        when:
            final result = run("checksum { ${settings} }", ['--genome', "${write('genome.fa', 'ACGT')}"] + args, [:], projectWithSchema())
        then:
            result.exit == 0
            result.count('CALL') == 2
            !result.output.contains('o checksum for') && !result.output.contains('without a checksum')
        where:
            settings                              | args
            'unlisted = false'                    | []
            ''                                    | ['-stub-run']
            "unlisted = 'error'"                  | ['-stub-run']
            "enabled = false; unlisted = 'error'" | []
    }

    def 'a parameter with a typed channel or value is read as the path it was given'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final samples = write('samples.csv', 'id\ns1\n')
            write('nextflow_schema.json', '{"properties": {"input": {"format": "file-path"}, "genome": {"format": "file-path"}}}')
            final script = write('typed.nf', '''
                nextflow.enable.types = true
                record Sample { id: String }
                params {
                    input: Channel<Sample>
                    genome: Value<Path>
                }
                process USE {
                    input:
                    genome: Path
                    script:
                    "cat ${genome}"
                }
                workflow { USE(params.genome) }
            '''.stripIndent())
        when:
            final result = run("checksum { unlisted = 'warn'; params { genome = '${digest(genome)}' } }", ['--input', "${samples}", '--genome', "${genome}"], [:], script)
        then:
            result.exit == 0
            result.output.contains('WARN: No checksum for these path parameters: input\n')
            result.output.contains('Reference checksums: 1 verified')
    }

    def 'a process with typed inputs is held too'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('typed.nf', '''
                nextflow.enable.types = true
                process USE {
                    input:
                    genome: Path
                    script:
                    "cat ${genome}"
                }
                workflow { USE(file(params.genome)) }
            '''.stripIndent())
        when:
            final result = run("params.genome = '${genome}'\nchecksum.params.genome = '${expected ?: digest(genome)}'", [], [:], script)
        then:
            (result.exit == 0) == succeeds
            result.count('NF_CHECKSUM') == 1
            result.count('USE') == (succeeds ? 1 : 0)
        where:
            expected  || succeeds
            null      || true
            '0' * 64  || false
    }

    def 'S3 objects are streamed without a copy'() {
        given:
            final genome = write("s3/bucket/it's genome.fa", 'ACGT')
            final log = dir.resolve('aws.log')
            Files.copy(Path.of('src/main/resources/nf-checksum/main.nf'), dir.resolve('module.nf'))
            final script = write('stream.nf', '''
                include { NF_CHECKSUM } from './module.nf'
                workflow { NF_CHECKSUM([0, 'genome.fa', 'sha256sum', 'aws s3 cp --only-show-errors', [params.source], []]).view { it.text } }
            '''.stripIndent())
        when:
            final result = run("checksum.enabled = false\nparams.source = \"${ChecksumProcess.quote("s3://bucket/it's genome.fa").replace('\\', '\\\\')}\"", [],
                [PATH: "${RESOURCES}/aws:${System.getenv('PATH')}".toString(), FAKE_AWS_ROOT: "${dir}/s3".toString(), FAKE_AWS_LOG: log.toString()], script)
        then:
            result.exit == 0
            result.output.contains("0\t${digest(genome)}")
            log.text == "s3 cp --only-show-errors s3://bucket/it's genome.fa -\n"
    }

    def 'settings meant for every process do not break the check'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final config = "checksum.params.genome = '${digest(genome)}'\n${setting}"
        when:
            final first = run(config, ['--genome', "${genome}", '--samples', '1'])
            final second = run(config, ['--genome', "${genome}", '--samples', '2', '-resume'])
        then:
            [first.hung, second.hung] == [false, false]
            [first.exit, second.exit] == [0, 0]
            [first, second]*.count('NF_CHECKSUM') == [1, 1]
            !Files.exists(dir.resolve('kept/digests.tsv'))
        where:
            setting << [
                "process { withName: '.*' { cache = 'lenient' } }",
                "process.storeDir = 'kept'",
                "process { withName: 'NF_.*' { publishDir = [path: 'kept', mode: 'move'] } }",
                "process { withName: 'NF_.*' { when = { false } } }",
            ]
    }

    def 'job arrays do not block the check'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final state = Files.createDirectories(dir.resolve('slurm'))
        when:
            final result = run("""
                checksum.params.genome = '${digest(genome)}'
                process { executor = 'slurm'; array = 5 }
                executor.queueStatInterval = '500ms'
            """, ['--genome', "${genome}"], [PATH: "${RESOURCES}/slurm:${System.getenv('PATH')}".toString(), FAKE_SLURM_STATE: state.toString()])
        then:
            !result.hung
            result.exit == 0
            result.count('CALL') == 2
    }

    def 'a run that is already ending is not held up by a late check'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('finish.nf', '''
                process FAIL {
                    script:
                    'exit 1'
                }
                process LONG {
                    script:
                    'sleep 6'
                }
                process SLOW {
                    input:
                    path(genome)
                    script:
                    Thread.sleep(4000)
                    "cat ${genome}"
                }
                workflow {
                    FAIL()
                    LONG()
                    SLOW(file(params.genome))
                }
            '''.stripIndent())
        when:
            final result = run("params.genome = '${genome}'\nchecksum.params.genome = '${digest(genome)}'\nprocess.errorStrategy = 'finish'", [], [:], script)
        then:
            !result.hung
            result.exit != 0
    }

    def 'a path that could be two files stops the run'() {
        given:
            write('site/refs/genome.fa', 'CORRUPT')
            final good = write('releases/refs/genome.fa', 'ACGT')
            Files.createDirectories(dir.resolve('releases/v2'))
            Files.createSymbolicLink(dir.resolve('site/current'), Path.of('../releases/v2'))
        when:
            final result = run("checksum.params.genome = '${digest(good)}'", ['--genome', "${dir}/site/current/../refs/genome.fa"])
        then:
            result.exit != 0
            result.tasks.empty
            result.output.contains("because '..' follows a symbolic link")
    }

    def 'a parameter that is a pattern stops the run'() {
        given:
            final genome = write('refs/genome.fa', 'ACGT')
        when:
            final result = run("checksum.params.genome = '${digest(genome)}'", ['--genome', "${dir}/refs/genome.{fa,fasta}"])
        then:
            result.exit != 0
            result.tasks.empty
            result.output.contains("its value is not one path")
    }

    def 'a pipeline with its own process called NF_CHECKSUM is refused'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('own.nf', '''
                process NF_CHECKSUM {
                    input:
                    path(genome)
                    script:
                    "cat ${genome}"
                }
                workflow { NF_CHECKSUM(file(params.genome)) }
            '''.stripIndent())
        when:
            final result = run("params.genome = '${genome}'\nchecksum.params.genome = '${'0' * 64}'", [], [:], script)
        then:
            result.exit != 0
            result.tasks.empty
            result.output.contains('already has a process called NF_CHECKSUM')
    }

    def 'a pipeline can ask for the expected checksum of any reference, with or without checks'() {
        given:
            final genome = write('refs/genome.fa', 'ACGT')
            final info = write('refs/vep/116/info.txt', 'info')
            final other = write('refs/other.fa', 'TTTT')
            final sums = write('vep.md5', "${digest(info, 'MD5')}  116/info.txt\n")
            final script = write('expected.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                process USE {
                    input:
                    path(genome)
                    script:
                    "cat \${genome}"
                    stub:
                    "true"
                }
                workflow {
                    println "top=\${expectedChecksum(params.genome)}"
                    channel.of('${info}', '${other}').map { name -> [file(name).name, expectedChecksum(file(name))] }.view { name, expected -> "\${name}=\${expected}" }
                    channel.value(file(params.genome)).map { path -> "value=\${expectedChecksum(path)?.digest}" }.view()
                    USE(file(params.genome))
                }
            """.stripIndent())
        when:
            final result = run("""
                params { genome = '${genome}'; vep = '${dir}/refs/vep' }
                checksum { enabled = ${enabled}; params { genome = '${digest(genome)}'; vep = '${sums}' }; report = 'checksums.tsv' }
            """, args, env, script)
        then:
            result.exit == 0
            result.output.contains("top=[algorithm:sha256, digest:${digest(genome)}]\n")
            result.output.contains("info.txt=[algorithm:md5, digest:${digest(info, 'MD5')}]\n")
            result.output.contains('other.fa=null\n')
            result.output.contains("value=${digest(genome)}\n")
            result.count('USE') == 1
            result.names('NF_CHECKSUM') == (checked ? ['NF_CHECKSUM (genome.fa)'] : [])
            Files.exists(dir.resolve('checksums.tsv')) == checked
            !checked || report()*.status == ['verified', 'not_used']
        where:
            enabled | args          | env                         || checked
            true    | []            | [:]                         || true
            true    | []            | [NXF_SYNTAX_PARSER: 'v1']   || true
            true    | ['-stub-run'] | [:]                         || false
            true    | ['-stub-run'] | [NXF_SYNTAX_PARSER: 'v1']   || false
            false   | []            | [:]                         || false
    }

    def 'the expected checksum is that of the final parameters'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final other = write('other.fa', 'TTTT')
            write('params.json', "{\"genome\": \"${other}\"}")
            final script = write('final.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                ${declaration.replace('DEFAULT', "'${genome}'")}
                workflow {
                    println "genome=\${expectedChecksum('${genome}')?.algorithm} other=\${expectedChecksum('${other}')?.algorithm}"
                }
            """.stripIndent())
        when:
            final result = run("checksum.params.genome = '${'0' * 64}'", args*.replace('OTHER', "${other}"), [:], script)
        then:
            result.exit == 0
            result.output.contains(expected)
        where:
            [declaration, args] << [['params { genome: Path = DEFAULT }', 'params.genome = DEFAULT'], [[], ['--genome', 'OTHER'], ['-params-file', 'params.json']]].combinations()
            expected = args.empty ? 'genome=sha256 other=null' : 'genome=null other=sha256'
    }

    def 'an expected checksum can be asked for before the workflow, if it stays true'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('early.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                params.genome = '${genome}'
                params.expected = expectedChecksum(params.genome)
                workflow { println params.expected }
            """.stripIndent())
        when:
            final result = run("checksum.params.genome = '${digest(genome)}'", [], [NXF_SYNTAX_PARSER: parser], script)
        then:
            result.exit == 0
            result.output.contains("[algorithm:sha256, digest:${digest(genome)}]")
        where:
            parser << ['v1', 'v2']
    }

    def 'what the script changes after it asked for an expected checksum is still checked'() {
        given:
            final genome = write('refs/genome.fa', 'ACGT')
            final extra = write('refs/extra.fa', 'WRONG')
            final sums = write('refs/SHA256SUMS', "${digest(genome)}  genome.fa\n")
            final newer = write('newer', "${digest(genome)}  genome.fa\n${'0' * 64}  extra.fa\n")
            final script = write('late.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                process USE {
                    input:
                    path(genome)
                    script:
                    "cat \${genome}"
                }
                workflow {
                    println "asked=\${expectedChecksum('${genome}')?.digest}"
                    ${change.replace('DIR', "${dir}")}
                    USE(file('${extra}').toRealPath())
                }
            """.stripIndent())
        when:
            final result = run("params.genome = '${dir}/link.fa'\nchecksum.params.genome = '${'0' * 64}'\nchecksum.manifests = '${sums}'", [], [:], script)
        then:
            result.exit != 0
            result.output.contains("asked=${digest(genome)}")
            result.count('USE') == 0
            result.output.contains('ERROR ~ Reference checksum mismatch')
        where:
            change << ["file('DIR/refs/extra.fa').mklink('DIR/link.fa')", "file('DIR/newer').copyTo('DIR/refs/SHA256SUMS')"]
    }

    def 'a mistake in the settings stops a run that asks for an expected checksum, and is printed once'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('mistake.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                process USE {
                    input:
                    path(genome)
                    script:
                    "cat \${genome}"
                    stub:
                    "true"
                }
                workflow {
                    ${call}
                    USE(file(params.genome))
                }
            """.stripIndent())
        when:
            final result = run("params.genome = '${genome}'\nchecksum.params.genom = '${'0' * 64}'", args, [:], script)
        then:
            result.exit != 0
            result.count('USE') == 0
            result.output.count("ERROR ~ There is a checksum for the parameter 'genom', but the pipeline has no such parameter\n") == 1
        where:
            call                                                                                     | args
            'expectedChecksum(params.genome)'                                                        | []
            'expectedChecksum(params.genome)'                                                        | ['-stub-run']
            'channel.value(params.genome).map { path -> expectedChecksum(path) }.view()'             | []
            'try { expectedChecksum(params.genome) } catch( Exception e ) { println "not checked" }' | []
    }

    def 'a parameter that changes after the pipeline asked for its checksum stops the run'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('changed.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                process USE {
                    input:
                    path(genome)
                    script:
                    "cat \${genome}"
                }
                workflow {
                    expectedChecksum(params.refs.genome)
                    params.refs.genome = '${write('other.fa', 'TTTT')}'
                    USE(file(params.refs.genome))
                }
            """.stripIndent())
        when:
            final result = run("params.refs.genome = '${genome}'\nchecksum.params.refs.genome = '${digest(genome)}'", [], [:], script)
        then:
            result.exit != 0
            result.count('USE') == 0
            result.output.contains("ERROR ~ A parameter or a file with checksums changed after the pipeline called expectedChecksum for ${genome}")
    }

    def 'a pipeline can ask in its output block, and in a stub run without the references'() {
        given:
            final script = write('output.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                process USE {
                    output:
                    path('out.txt')
                    script:
                    "exit 1"
                    stub:
                    "touch out.txt"
                }
                workflow {
                    main:
                    used = USE()
                    publish:
                    used = used
                }
                output {
                    used { path "by/\${expectedChecksum('/absent/genome.fa').digest.take(8)}" }
                }
            """.stripIndent())
        when:
            final result = run("outputDir = '${dir}/results'\nchecksum.files = ['/absent/genome.fa': '${'0' * 64}']", ['-stub-run'], [:], script)
        then:
            result.exit == 0
            Files.exists(dir.resolve('results/by/00000000/out.txt'))
    }

    def 'a pipeline can still ask after one of its tasks failed'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('failing.nf', '''
                include { expectedChecksum } from 'plugin/nf-checksum'
                process USE {
                    input:
                    path(genome)
                    script: 'exit 3'
                }
                workflow {
                    def genome = params.genome
                    workflow.onError { println "onError=${expectedChecksum(genome).digest}" }
                    workflow.onComplete { println "onComplete=${expectedChecksum(genome).digest}" }
                    USE(file(genome))
                }
            '''.stripIndent())
        when:
            final result = run("params.genome = '${genome}'\nchecksum.params.genome = '${digest(genome)}'", [], [NXF_SYNTAX_PARSER: parser], script)
        then:
            result.exit != 0
            ['onError', 'onComplete'].every { result.output.contains("${it}=${digest(genome) - 'sha256:'}") }
        where:
            parser << ['v1', 'v2']
    }

    def 'a task cannot ask for an expected checksum, since it has its own path for each file'() {
        given:
            final genome = write('genome.fa', 'ACGT')
            final script = write('task.nf', """
                include { expectedChecksum } from 'plugin/nf-checksum'
                process USE {
                    input:
                    path(genome)
                    ${body}
                }
                workflow { USE(file(params.genome)) }
            """.stripIndent())
        when:
            final result = run("params.genome = '${genome}'\nchecksum.params.genome = '${digest(genome)}'", [], [NXF_SYNTAX_PARSER: parser], script)
        then:
            result.exit != 0
            result.output.contains('Call expectedChecksum in the workflow rather than in a task')
        where:
            [body, parser] << [['script: "echo \${expectedChecksum(genome)}"', 'script: "echo \${expectedChecksum(file("\${genome}"))}"', 'exec: println expectedChecksum(genome.fileName)'], ['v1', 'v2']].combinations()
    }
}
