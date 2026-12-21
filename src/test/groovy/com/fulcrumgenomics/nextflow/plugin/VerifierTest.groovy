package com.fulcrumgenomics.nextflow.plugin

import nextflow.file.FileHolder
import nextflow.processor.TaskId
import nextflow.processor.TaskProcessor
import nextflow.processor.TaskRun
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class VerifierTest extends Specification {

    @TempDir
    Path dir

    private TaskRun task(int id, Path... inputs) {
        final processor = Mock(TaskProcessor) { getName() >> 'ALIGN' }
        final files = inputs.collect { new FileHolder(it) }
        final task = Spy(TaskRun) {
            getInputFiles() >> files
            lazyName() >> 'ALIGN (1)'
        }
        task.id = TaskId.of(id)
        task.processor = processor
        task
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
            verifier(genome).submitted(task(1, genome))
        then:
            final e = thrown(ChecksumException)
            e.message == "Task 'ALIGN (1)' was submitted before its references were verified: genome.fa"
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
            verifier.submitted(admitted)
            verifier.submitted(task(2, other))
        then:
            noExceptionThrown()
            launches == [1]
    }
}
