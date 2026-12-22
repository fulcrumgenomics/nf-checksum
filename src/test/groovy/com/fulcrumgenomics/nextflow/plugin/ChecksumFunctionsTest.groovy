package com.fulcrumgenomics.nextflow.plugin

import nextflow.Session
import nextflow.processor.TaskPath
import nextflow.script.ScriptBinding.ParamsMap
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ChecksumFunctionsTest extends Specification {

    static final String A = 'a' * 64
    static final UUID ID = UUID.randomUUID()

    @TempDir
    Path dir

    private final AtomicInteger loads = new AtomicInteger()

    private Session session(Map checksum, Map params = [:]) {
        final config = [checksum: checksum]
        final given = new ParamsMap(params)
        Mock(Session) {
            getConfig() >> { loads.incrementAndGet(); Thread.sleep(20); config }
            getParams() >> given
            getBaseDir() >> dir
            getUniqueId() >> ID
        }
    }

    private ChecksumFunctions functions(Map checksum, Map params = [:]) {
        final functions = new ChecksumFunctions()
        functions.init(session(checksum, params))
        functions
    }

    def 'a file is given as a path or as text'() {
        given:
            final genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
            final functions = functions(files: [(genome.toString()): "SHA-256:${A.toUpperCase()}".toString()])
        expect:
            functions.expectedChecksum(genome) == [algorithm: 'sha256', digest: A]
            functions.expectedChecksum(genome.toString()) == [algorithm: 'sha256', digest: A]
            functions.expectedChecksum("${dir}/genome.fa") == [algorithm: 'sha256', digest: A]
            functions.expectedChecksum("${dir}/other.fa") == null
    }

    def 'an argument that is not one path is an error rather than a file without a checksum'() {
        when:
            functions([:]).expectedChecksum(value)
        then:
            final e = thrown(IllegalArgumentException)
            e.message.contains(reason)
        where:
            value                                     || reason
            null                                      || 'expectedChecksum needs one path, but it was given: null'
            ''                                        || 'expectedChecksum needs one path, but it was given: '
            ['/r/a.fa', '/r/b.fa']                    || 'expectedChecksum needs one path, but it was given: [/r/a.fa, /r/b.fa]'
            '/r/*.fa'                                 || 'expectedChecksum needs one path, but it was given: /r/*.fa'
            new TaskPath(Path.of('/r/a.fa'))          || 'Call expectedChecksum in the workflow rather than in a task'
            Path.of("/w/stage-${ID}/0d/b2/a.fa")      || 'Call expectedChecksum in the workflow rather than in a task'
    }

    def 'once the script has run, every thread gets the answers of the check, which is read once'() {
        given:
            def genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
            def sums = Files.writeString(dir.resolve('SHA256SUMS'), "${A}  genome.fa\n")
            def session = session([enabled: enabled, manifests: sums.toString()])
            def functions = new ChecksumFunctions()
            functions.init(session)
            def start = new CountDownLatch(1)
            def pool = Executors.newFixedThreadPool(16)
        when:
            enabled ? References.start(session) : References.settle(session)
            def answers = (1..16).collect { pool.submit({ start.await(); functions.expectedChecksum(genome) } as Callable) }
            start.countDown()
        then:
            answers*.get().unique() == [[algorithm: 'sha256', digest: A]]
            loads.get() == 1
        when:
            sums.text = "${'b' * 64}  genome.fa\n"
        then:
            functions.expectedChecksum(genome).digest == A
            loads.get() == 1
        cleanup:
            pool.shutdownNow()
        where:
            enabled << [true, false]
    }

    def 'a call that comes while the check reads the checksums waits for it'() {
        given:
            def genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes).toString()
            def reading = new CountDownLatch(1)
            def release = new CountDownLatch(1)
            def isFirst = new AtomicBoolean(true)
            def config = [:].withDefault {
                if (isFirst.getAndSet(false)) {
                    reading.countDown()
                    release.await()
                }
                [params: [genome: A]]
            }
            def session = Mock(Session) {
                getConfig() >> config
                getParams() >> new ParamsMap([genome: genome])
                getBaseDir() >> dir
                getUniqueId() >> ID
            }
            def functions = new ChecksumFunctions()
            functions.init(session)
            def pool = Executors.newFixedThreadPool(2)
            def start = pool.submit({ References.start(session) } as Callable)
            reading.await(10, TimeUnit.SECONDS)
            def answer = pool.submit({ functions.expectedChecksum(genome) } as Callable)
        when:
            answer.get(500, TimeUnit.MILLISECONDS)
        then:
            thrown(TimeoutException)
        when:
            release.countDown()
        then:
            start.get(10, TimeUnit.SECONDS) != null
            answer.get(10, TimeUnit.SECONDS).digest == A
        cleanup:
            release.countDown()
            pool.shutdownNow()
    }

    def 'text for the copy that nextflow makes of a remote file is refused too'() {
        when:
            functions([:]).expectedChecksum("/w/stage-${ID}/0d/b2/a.fa".toString())
        then:
            final e = thrown(IllegalArgumentException)
            e.message.startsWith('Call expectedChecksum in the workflow rather than in a task')
    }

    def 'threads that ask for paths and patterns at the same time do not mix them up'() {
        given:
            def functions = functions([:])
            def pool = Executors.newFixedThreadPool(8)
        when:
            def wrong = (1..8).collect { thread ->
                pool.submit({
                    (1..20000).count { References.onePath(thread % 2 ? '/r/*.fa' : '/r/genome.fa') as boolean == (thread % 2 == 1) }
                } as Callable)
            }
        then:
            wrong*.get().sum() == 0
        cleanup:
            pool.shutdownNow()
    }

    def 'a mistake in the settings reads the same as when the check finds it'() {
        when:
            functions(checksum).expectedChecksum('/r/genome.fa')
        then:
            final e = thrown(IllegalArgumentException)
            e.message.startsWith(reason)
        where:
            checksum                       || reason
            [files: ['nope://x/y': A]]     || 'Could not verify reference checksums: '
            [enabled: 'maybe']             || 'The setting checksum.enabled must be true or false, but it is: maybe'
    }

    def 'an answer has to stay true until the check starts'() {
        given:
            final refs = [genome: '/r/genome.fa', outdir: '/r/out']
            final sums = Files.writeString(dir.resolve('SHA256SUMS'), "${A}  a.fa\n")
            ['a.fa', 'b.fa'].each { Files.writeString(dir.resolve(it), it) }
            final session = session([params: [refs: [genome: A, outdir: false]], manifests: sums.toString()], [refs: refs])
            final functions = new ChecksumFunctions()
            functions.init(session)
            functions.expectedChecksum(asked.replace('DIR', "${dir}"))
        when:
            change.call(refs, sums)
            final references = References.start(session)
        then:
            references.expected(Path.of(refs.genome)).hex == A
        where:
            asked            | change
            '/r/genome.fa'   | { given, file -> }
            '/r/genome.fa'   | { given, file -> given.outdir = '/r/other' }
            '/r/unlisted.fa' | { given, file -> given.genome = '/r/other.fa' }
            'DIR/a.fa'       | { given, file -> file << "${'b' * 64}  b.fa\n" }
    }

    def 'the run stops if an answer is no longer true when the check starts'() {
        given:
            final refs = [genome: '/r/genome.fa']
            final sums = Files.writeString(dir.resolve('SHA256SUMS'), "${A}  a.fa\n")
            Files.writeString(dir.resolve('a.fa'), 'a')
            final session = session([params: [refs: [genome: A]], manifests: sums.toString()], [refs: refs])
            final functions = new ChecksumFunctions()
            functions.init(session)
            functions.expectedChecksum(asked.replace('DIR', "${dir}"))
            change.call(refs, sums)
        when:
            References.start(session)
        then:
            final e = thrown(ChecksumException)
            e.message == "A parameter or a file with checksums changed after the pipeline called expectedChecksum for ${asked.replace('DIR', "${dir}")}, which gave ${gave} and would now give ${gives}; call it after the change"
        where:
            asked          | change                                                  | gave          | gives
            '/r/genome.fa' | { given, file -> given.genome = '/r/other.fa' }           | "sha256:${A}" | 'no checksum'
            '/r/other.fa'  | { given, file -> given.genome = '/r/other.fa' }           | 'no checksum' | "sha256:${A}"
            'DIR/a.fa'     | { given, file -> file.text = "${'b' * 64}  a.fa\n" }     | "sha256:${A}" | "sha256:${'b' * 64}"
    }

    def 'everything is read again for each call while the script runs'() {
        given:
            final refs = [genome: '/r/genome.fa']
            final sums = Files.writeString(dir.resolve('SHA256SUMS'), "${A}  a.fa\n")
            final functions = new ChecksumFunctions()
            functions.init(session([params: [refs: [genome: A]], manifests: sums.toString()], [refs: refs]))
            functions.expectedChecksum('/r/genome.fa')
        when:
            refs.genome = '/r/other.fa'
            sums << "${A}  b.fa\n"
        then:
            functions.expectedChecksum('/r/other.fa').digest == A
            functions.expectedChecksum("${dir}/b.fa").digest == A
        when:
            functions.expectedChecksum('/r/genome.fa')
        then:
            final e = thrown(IllegalArgumentException)
            e.message.startsWith('A parameter or a file with checksums changed after the pipeline called expectedChecksum for /r/genome.fa')
    }

    def 'a parameter or a file that the script has yet to make is no error until the script has run'() {
        given:
            final params = [:]
            final session = session([params: [genome: A], files: [("${dir}/late.fa".toString()): A]], params)
            final functions = new ChecksumFunctions()
            functions.init(session)
        expect:
            functions.expectedChecksum("${dir}/late.fa").digest == A
        when:
            References.start(session)
        then:
            final e = thrown(ChecksumException)
            e.message.contains(missing)
        where:
            missing << ["There is a checksum for the parameter 'genome', but the pipeline has no such parameter"]
    }

    def 'an answer that was given before a parameter was set has to be true as well'() {
        given:
            final refs = [:]
            final session = session([params: ['refs.genome': A]], [refs: refs])
            final functions = new ChecksumFunctions()
            functions.init(session)
            functions.expectedChecksum('/r/genome.fa')
            refs.genome = '/r/genome.fa'
        when:
            References.settle(session)
        then:
            final e = thrown(ChecksumException)
            e.message.contains('which gave no checksum and would now give sha256:')
    }

    def 'references may be absent when nothing is checked'() {
        given:
            Files.writeString(dir.resolve('SHA256SUMS'), "${A}  absent.fa\n")
            Files.writeString(dir.resolve('vep.sha256'), "${A}  116/info.txt\n")
            final checksum = [enabled: false, files: ['/r/genome.fa': A], manifests: "${dir}/SHA256SUMS".toString(), params: [vep: "${dir}/vep.sha256".toString()]]
            final functions = functions(checksum, [vep: '/r/vep'])
        expect:
            ['/r/genome.fa', "${dir}/absent.fa", '/r/vep/116/info.txt'].every { functions.expectedChecksum(it).digest == A }
    }
}
