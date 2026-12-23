package com.fulcrumgenomics.nextflow.plugin

import com.fulcrumgenomics.nextflow.plugin.Reference.Status
import groovy.transform.CompileDynamic
import groovy.transform.CompileStatic
import groovy.transform.TupleConstructor
import groovy.util.logging.Slf4j
import nextflow.Session
import nextflow.executor.local.LocalTaskHandler
import nextflow.processor.ErrorStrategy
import nextflow.processor.TaskHandler
import nextflow.processor.TaskId
import nextflow.processor.TaskRun
import nextflow.util.Duration

import java.util.concurrent.ConcurrentHashMap

/** Holds back each task that needs a reference until that reference is verified, and checks each reference once. */
@Slf4j(category = 'nextflow.checksum')
@CompileStatic
class Verifier {

    @TupleConstructor
    private static class HeldTask {
        final TaskRun task
        final Collection<Reference> references
        final Runnable launch
    }

    private final Session session
    private final ChecksumProcess process
    private final References references
    private final boolean verifiesCached
    private final List<List<Reference>> batches = Collections.synchronizedList(new ArrayList<List<Reference>>())
    private final List<HeldTask> held = []
    private final List<List<Reference>> needed = []
    private final Deque<List<Reference>> nextJobs = new ArrayDeque<>()
    private final Set<TaskId> admitted = ConcurrentHashMap.newKeySet()
    private int running
    private boolean closing
    private volatile boolean stopped

    Verifier(Session session, ChecksumProcess process, References references, boolean verifiesCached = false) {
        this.session = session
        this.process = process
        this.references = references
        this.verifiesCached = verifiesCached
    }

    /** Launch the task now if its references are verified, or else as soon as they are, unless a check has failed. */
    void admit(TaskRun task, Runnable submit) {
        final Runnable launch = {
            admitted.add(task.id)
            submit.run()
        }
        final used = ChecksumProcess.owns(task.processor) ? [] as Set<Reference> : references.usedBy(task.inputFiles)
        synchronized (this) {
            if (stopped) {
                return
            }
            final unverified = used.findAll { !it.verified }
            if (unverified) {
                log.debug "Holding task '${task.lazyName()}' until ${unverified.size()} reference(s) are verified"
                held << new HeldTask(task, unverified, launch)
                check(unverified.findAll { it.unchecked })
                return
            }
        }
        launch.run()
    }

    /** Stop the run if a task that uses an unverified reference was submitted without being admitted. */
    void submitted(TaskHandler handler) {
        final task = handler.task
        if (stopped) {
            kill(handler)
            return
        }
        if (admitted.remove(task.id) || ChecksumProcess.owns(task.processor)) {
            return
        }
        final unverified = references.usedBy(task.inputFiles).findAll { !it.verified }
        if (unverified) {
            throw new ChecksumException("Task '${task.lazyName()}' was submitted before its references were verified: ${unverified*.name.join(', ')}")
        }
    }

    /** A cached task does not run again, so it never waits for a check, and only starts one when the config asks for that. */
    synchronized void cached(TaskRun task) {
        final used = references.usedBy(task.inputFiles)
        used.each { it.reused = true }
        final unchecked = used.findAll { it.unchecked }
        if (verifiesCached && !stopped) {
            check(unchecked)
        }
        else {
            unchecked.each { it.status = Status.CACHED }
        }
    }

    /** No task needs another check, so end the process once every job that waits for its turn is submitted. */
    synchronized void close() {
        closing = true
        closeWhenSubmitted()
    }

    private void closeWhenSubmitted() {
        if (closing && (stopped || !needed && !nextJobs)) {
            closing = false
            process.close()
        }
    }

    void completed(TaskHandler handler) {
        final task = handler.task
        if (task.aborted || task.errorAction == ErrorStrategy.RETRY) {
            return
        }
        final id = task.context.get('id') as int
        final batch = batches[id]
        if (task.failed) {
            stopped = true
            final failed = new Reference.Job(id, batch.size(), task.workDir)
            batch.each {
                it.job = failed
                it.status = Status.FAILED
            }
            return
        }
        final results = ChecksumProcess.results(task)
        final job = new Reference.Job(id, batch.size(), task.workDir, duration(results.seconds), results.finished)
        batch.eachWithIndex { Reference reference, int index ->
            reference.job = job
            reference.computed = results[index.toString()]
            reference.status = !reference.computed ? Status.FAILED : reference.computed == reference.expected.hex ? Status.VERIFIED : Status.MISMATCHED
        }
        if (!batch.every { it.verified }) {
            stopped = true
            throw new ChecksumException([describe(batch.findAll { it.status == Status.MISMATCHED }), unreadable(batch.findAll { it.status == Status.FAILED })].findAll().join('\n'))
        }
        log.debug "Verified ${Reference.describe(batch)}"
        synchronized (this) {
            running--
            submitJobs()
            closeWhenSubmitted()
        }
        release()
    }

    /** The files that one task needs from one checksum file are always checked by the same job. */
    private void check(Collection<Reference> unchecked) {
        if (unchecked) {
            unchecked.each { it.status = Status.CHECKING }
            needed.addAll(unchecked.groupBy { [it.setting, it.expected.algorithm, it.onS3] }.values())
            submitJobs()
        }
    }

    /** Spread the files that became needed while every job was busy over the next jobs, since each job may have to queue. */
    private void submitJobs() {
        while (!stopped && running < process.maxJobs) {
            if (!nextJobs) {
                nextJobs.addAll(split(needed, process.maxJobs))
                needed.clear()
            }
            if (!nextJobs) {
                return
            }
            final batch = nextJobs.poll()
            running++
            batches << batch
            process.submit(batches.size() - 1, Reference.describe(batch), batch)
        }
    }

    /** At most this many jobs for each algorithm, where files on S3 are kept apart because only they can be streamed. */
    private static List<List<Reference>> split(List<List<Reference>> groups, int jobs) {
        groups.groupBy { [it.first().expected.algorithm, it.first().onS3] }.values().collectMany { alike ->
            final split = (0..<Math.min(jobs, alike.size())).collect { [] as List<Reference> }
            alike.eachWithIndex { group, index -> split[index % split.size()].addAll(group) }
            split
        }
    }

    private void release() {
        final List<HeldTask> ready
        synchronized (this) {
            ready = held.findAll { task -> task.references.every { it.verified } }
            held.removeAll(ready)
        }
        ready.each { waiting ->
            try {
                if (!stopped && !session.aborted) {
                    waiting.launch.run()
                }
            }
            catch (Throwable e) {
                failed(waiting.task, e)
            }
        }
    }

    /** Leave the error to Nextflow, as if the task had never waited, through a method that only dynamic code can call. */
    @CompileDynamic
    private static void failed(TaskRun task, Throwable error) {
        task.processor.handleException(error, task)
    }

    /** How long a job took, unless its shell printed something else, since a run never fails for that. */
    private static Duration duration(String seconds) {
        final text = seconds?.replace(',', '.')
        text?.isBigDecimal() ? Duration.of((long) (text.toBigDecimal() * 1000)) : null
    }

    /** Nextflow misses a job that was being submitted while the run was stopped, but not a local task, which starts later. */
    private void kill(TaskHandler handler) {
        if (session.disableJobsCancellation || handler instanceof LocalTaskHandler) {
            return
        }
        handler.task.aborted = true
        try {
            handler.kill()
        }
        catch (Exception e) {
            log.debug "Could not kill task '${handler.task.lazyName()}': ${e.message}"
        }
    }

    private static String consequence(List<Reference> failed, String them) {
        if (!failed.any { it.reused }) {
            return "so no task that needs ${them} was started"
        }
        "so no new task that needs ${them} was started, but cached tasks have used ${failed.size() == 1 ? 'it' : 'at least one of them'}"
    }

    private static String unreadable(List<Reference> failed) {
        if (!failed) {
            return ''
        }
        final one = failed.size() == 1
        "Could not read ${one ? 'this reference' : 'these references'}, ${consequence(failed, one ? 'it' : 'them')}:\n  ${failed*.uri.join('\n  ')}\nThe reason is in ${failed.first().job.workDir.resolve('.command.err').toUriString()}"
    }

    private String describe(List<Reference> mismatched) {
        if (!mismatched) {
            return ''
        }
        final details = mismatched.collect { reference ->
            "  ${reference.uri}\n    expected: ${reference.expected}\n    computed: ${reference.computed ? "${reference.expected.algorithm}:${reference.computed}" : 'nothing'}"
        }
        final settings = mismatched.findResults { references.settingFor(it) }.unique()
        final hint = settings ? "\nTo use a different reference on purpose, change its checksum too: ${settings.join(', ')}" : ''
        "Reference checksum mismatch, ${consequence(mismatched, mismatched.size() == 1 ? 'this file' : 'these files')}:\n${details.join('\n')}${hint}"
    }
}
