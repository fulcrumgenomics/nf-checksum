package com.fulcrumgenomics.nextflow.plugin

import nextflow.Session
import nextflow.executor.local.LocalTaskHandler
import nextflow.file.FileHolder
import nextflow.processor.TaskContext
import nextflow.processor.TaskHandler
import nextflow.processor.TaskId
import nextflow.processor.TaskProcessor
import nextflow.processor.TaskRun
import nextflow.trace.event.TaskEvent
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class VerifierTest extends Specification {

    @TempDir
    Path dir

    private TaskRun task(int id, Path... inputs) {
        taskIn(null, id, inputs)
    }

    private TaskRun taskIn(String image, int id, Path... inputs) {
        final processor = Mock(TaskProcessor) { getName() >> 'ALIGN' }
        final files = inputs.collect { new FileHolder(it) }
        final task = Spy(TaskRun) {
            getInputFiles() >> files
            getContainer() >> image
            isContainerEnabled() >> (image != null)
            lazyName() >> 'ALIGN (1)'
        }
        task.id = TaskId.of(id)
        task.processor = processor
        task
    }

    private TaskHandler handler(TaskRun task) {
        Mock(TaskHandler) { getTask() >> task }
    }

    private Verifier verifier(Path genome) {
        final references = new References()
        references.add(genome, new Digest('md5', 'a' * 32), 'params.genome')
        new Verifier(null, null, references)
    }

    def 'a task that went around the check stops the run'() {
        given:
            final genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
        when:
            verifier(genome).submitted(handler(task(1, genome)))
        then:
            final e = thrown(ChecksumException)
            e.message == "Task 'ALIGN (1)' was submitted before its references were verified: genome.fa"
    }

    private TaskHandler check(int id, String computed, String seconds = '0.120') {
        final task = Spy(TaskRun)
        task.context = Mock(TaskContext) { get('id') >> id }
        task.workDir = Files.createDirectories(dir.resolve("check${id}"))
        task.workDir.resolve('digests.tsv').text = "0\t${computed}\nseconds\t${seconds}\nfinished\t2026-12-21T18:30:00Z\n"
        handler(task)
    }

    def 'after a mismatch no task is started, even one whose own reference is good'() {
        given:
            final good = Files.write(dir.resolve('good.fa'), 'ACGT'.bytes)
            final bad = Files.write(dir.resolve('bad.fa'), 'TTTT'.bytes)
            final references = new References()
            references.add(good, new Digest('md5', 'a' * 32), 'params.good')
            references.add(bad, new Digest('md5', 'a' * 32), 'params.bad')
            final verifier = new Verifier(Mock(Session), Mock(ChecksumProcess) { getMaxJobs() >> 4 }, references)
            final late = Mock(TaskHandler)
            final local = Mock(LocalTaskHandler)
            final launches = []
            verifier.admit(task(1, good)) { launches << 'good' }
            verifier.admit(task(2, bad)) { launches << 'bad' }
        when:
            verifier.completed(check(1, 'b' * 32))
        then:
            thrown(ChecksumException)
        when:
            verifier.completed(check(0, 'a' * 32))
            verifier.admit(task(3, good)) { launches << 'late' }
        then:
            launches == []
            references.all*.verified == [true, false]
        when: 'a job that was being submitted is only now in the queue'
            verifier.submitted(late)
        then:
            late.getTask() >> task(4, good)
            1 * late.kill()
        when: 'a local task may not have a process to kill yet'
            verifier.submitted(local)
        then:
            local.getTask() >> task(5, good)
            0 * local.kill()
    }

    private List<List<Reference>> checkAll(References references, List<List<Path>> inputs, int maxJobs) {
        final jobs = []
        final process = Mock(ChecksumProcess) {
            getMaxJobs() >> maxJobs
            submit(_, _, _) >> { int id, String label, List<Reference> batch -> jobs << batch }
        }
        final verifier = new Verifier(Mock(Session), process, references)
        final launched = []
        inputs.eachWithIndex { paths, index ->
            verifier.admit(task(index, *paths)) {
                assert references.usedBy(paths.collect { new FileHolder(it) }).every { it.verified }
                launched << index
            }
        }
        for (int done = 0; done < jobs.size(); done++) {
            assert jobs.size() - done <= maxJobs
            final finished = check(done, 'a' * 32)
            finished.task.workDir.resolve('digests.tsv').text = jobs[done].withIndex().collect { it, index -> "${index}\t${it.expected.hex}\n" }.join('') + 'seconds\t1\nfinished\t2026-12-21T18:30:00Z\n'
            verifier.completed(finished)
        }
        assert launched.sort() == inputs.indices.toList()
        jobs
    }

    def 'files that many tasks need one by one are checked by a few jobs'() {
        given:
            final paths = (1..count).collect { Files.write(dir.resolve("ref${it}.fa"), 'ACGT'.bytes) }
            final references = new References()
            paths.each { references.add(it, new Digest('md5', 'a' * 32), source) }
        when:
            final jobs = checkAll(references, paths.collect { [it] }, maxJobs)
        then:
            jobs*.size() == sizes
            jobs.flatten().toSet() == references.all.toSet()
        where:
            count | maxJobs | source          || sizes
            3     | 4       | 'files'         || [1, 1, 1]
            100   | 4       | 'files'         || [1, 1, 1, 1, 24, 24, 24, 24]
            100   | 4       | '/refs/MD5SUMS' || [1, 1, 1, 1, 24, 24, 24, 24]
            10    | 1       | 'files'         || [1, 9]
    }

    def 'one task that needs many files starts one job for each checksum file but few for single files'() {
        given:
            final paths = (1..40).collect { Files.write(dir.resolve("ref${it}.fa"), 'ACGT'.bytes) }
            final references = new References()
            paths.each { references.add(it, new Digest('md5', 'a' * 32), source) }
        expect:
            checkAll(references, [paths], 4)*.size() == sizes
        where:
            source          || sizes
            'files'         || [10, 10, 10, 10]
            '/refs/MD5SUMS' || [40]
    }

    def 'a task waits for all of its references, which other tasks may share'() {
        given:
            final paths = (1..30).collect { Files.write(dir.resolve("ref${it}.fa"), 'ACGT'.bytes) }
            final references = new References()
            paths.each { references.add(it, new Digest('md5', 'a' * 32), 'files') }
        expect:
            checkAll(references, (0..<60).collect { [paths[it % 30], paths[(it * 7 + 3) % 30], paths[(it * 11 + 5) % 30]].unique() }, 4).flatten().toSet() == references.all.toSet()
    }

    def 'files on S3 have jobs of their own because only they can be streamed'() {
        given:
            final groups = (1..12).collect { number -> [Stub(Reference) { getExpected() >> new Digest('md5', 'a' * 32); isOnS3() >> (number % 3 == 0) }] }
        expect:
            Verifier.split(groups, 4).every { it*.onS3.unique().size() == 1 }
            Verifier.split(groups, 4).flatten().size() == 12
    }

    def 'one unreadable file does not hide what the job found for the others'() {
        given:
            final paths = ['good', 'bad', 'unreadable'].collect { Files.write(dir.resolve("${it}.fa"), 'ACGT'.bytes) }
            final references = new References()
            paths.each { references.add(it, new Digest('md5', 'a' * 32), '/refs/MD5SUMS') }
            final verifier = new Verifier(Mock(Session), Mock(ChecksumProcess) { getMaxJobs() >> 4 }, references)
            verifier.admit(task(1, *paths)) { assert false }
            final finished = check(0, 'a' * 32)
            finished.task.workDir.resolve('digests.tsv').text = "0\t${'a' * 32}\n1\t${'b' * 32}\nseconds\t1\nfinished\t2026-12-21T18:30:00Z\n"
        when:
            verifier.completed(finished)
        then:
            final e = thrown(ChecksumException)
            e.message.contains("bad.fa\n    expected: md5:${'a' * 32}\n    computed: md5:${'b' * 32}")
            e.message.contains("Could not read this reference, so no task that needs it was started:\n  ${paths[2]}\n")
            references.all*.status*.name() == ['VERIFIED', 'MISMATCHED', 'FAILED']
    }

    def 'a time that cannot be read does not fail a check'() {
        given:
            final genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
            final references = new References()
            references.add(genome, new Digest('md5', 'a' * 32), 'params.genome')
            final verifier = new Verifier(Mock(Session), Mock(ChecksumProcess) { getMaxJobs() >> 4 }, references)
            verifier.admit(task(1, genome)) { }
        when:
            verifier.completed(check(0, 'a' * 32, '+ compute_all'))
        then:
            references.all.first().verified
            new ChecksumReport(references.all, 'happy_euler').toSummary(false).endsWith('  verified')
    }

    def 'the observer stops the run when a task goes around the check'() {
        given:
            final genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
            final session = Mock(Session)
            final observer = new ChecksumObserver()
            observer.@session = session
            observer.@verifier = verifier(genome)
        when:
            observer.onTaskSubmit(new TaskEvent(handler(task(1, genome)), null))
        then:
            1 * session.abort(_ as ChecksumException)
    }

    def 'no task is started once an error has stopped the run'() {
        given:
            final genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
            final references = new References()
            references.add(genome, new Digest('md5', 'a' * 32), 'params.genome')
            boolean aborted = false
            final session = Mock(Session) { isAborted() >> { aborted } }
            final verifier = new Verifier(session, Mock(ChecksumProcess) { getMaxJobs() >> 4 }, references)
            final started = []
            (1..3).each { id -> verifier.admit(task(id, genome)) { started << id; aborted = true } }
        when:
            verifier.completed(check(0, 'a' * 32))
        then:
            started == [1]
    }

    def 'one job never mixes algorithms'() {
        given:
            final paths = (1..20).collect { Files.write(dir.resolve("ref${it}.fa"), 'ACGT'.bytes) }
            final references = new References()
            paths.eachWithIndex { path, index -> references.add(path, index % 2 ? new Digest('md5', 'a' * 32) : new Digest('sha1', 'a' * 40), 'files') }
        expect:
            checkAll(references, [paths], 4).every { it*.expected*.algorithm.unique().size() == 1 }
    }

    def 'the time of a check is what the job measured'() {
        given:
            final genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
            final references = new References()
            references.add(genome, new Digest('md5', 'a' * 32), 'params.genome')
            final verifier = new Verifier(Mock(Session), Mock(ChecksumProcess) { getMaxJobs() >> 4 }, references)
            verifier.admit(task(1, genome)) { }
        when:
            verifier.completed(check(0, 'a' * 32, seconds))
        then:
            references.all.first().job.elapsed.millis == millis
        where:
            seconds   || millis
            '0.120'   || 120
            '596,004' || 596004
    }

    def 'a task needs the image file that it runs in'() {
        given:
            final file = Files.write(dir.resolve('the tools (1).sif'), 'image'.bytes)
            final references = new References()
            references.add(file, new Digest('md5', 'a' * 32), 'params.image')
            final verifier = new Verifier(Mock(Session), Mock(ChecksumProcess) { getMaxJobs() >> 4 }, references)
            final launches = []
        when:
            verifier.admit(taskIn(image.replace('DIR', dir.toString()), 1)) { launches << 1 }
        then:
            launches == (held ? [] : [1])
            references.all*.status*.name() == [held ? 'CHECKING' : 'NOT_USED']
        where:
            image                           || held
            'DIR/the\\ tools\\ \\(1\\).sif' || true
            'DIR/other.sif'                 || false
            'docker://ubuntu:24.04'         || false
            'ubuntu:24.04'                  || false
    }

    def 'an image file that only cached tasks used is reported as such'() {
        given:
            final image = Files.write(dir.resolve('tools.sif'), 'image'.bytes)
            final references = new References()
            references.add(image, new Digest('md5', 'a' * 32), 'params.image')
        when:
            new Verifier(null, null, references).cached(taskIn(image.toString(), 1))
        then:
            references.all*.status*.name() == ['CACHED']
    }

    def 'a task that was admitted or needs no reference is fine'() {
        given:
            final genome = Files.write(dir.resolve('genome.fa'), 'ACGT'.bytes)
            final other = Files.write(dir.resolve('other.fa'), 'ACGT'.bytes)
            final verifier = verifier(genome)
            final admitted = task(1, other)
            final launches = []
        when:
            verifier.admit(admitted) { launches << 1 }
            verifier.submitted(handler(admitted))
            verifier.submitted(handler(task(2, other)))
        then:
            noExceptionThrown()
            launches == [1]
    }
}
