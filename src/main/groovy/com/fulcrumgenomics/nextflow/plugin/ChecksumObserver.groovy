package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import nextflow.Session
import nextflow.container.inspect.ContainerInspectMode
import nextflow.processor.TaskProcessor
import nextflow.trace.TraceObserverV2
import nextflow.trace.event.TaskEvent

import java.util.concurrent.atomic.AtomicInteger

/** Ties the verifier to the life of a run. */
@Slf4j(category = 'nextflow.checksum')
@CompileStatic
class ChecksumObserver implements TraceObserverV2 {

    private static final Map<Session, Verifier> VERIFIERS = Collections.synchronizedMap(new WeakHashMap<Session, Verifier>())

    private final AtomicInteger openProcesses = new AtomicInteger()
    private Session session
    private Throwable failure
    private ChecksumConfig config
    private ChecksumProcess process
    private References references
    private Verifier verifier

    static Verifier verifierOf(Session session) {
        VERIFIERS.get(session)
    }

    @Override
    void onFlowCreate(Session session) {
        this.session = session
        try {
            start()
        }
        catch (Throwable e) {
            failure = e
        }
    }

    private void start() {
        final config = new ChecksumConfig((session.config.checksum ?: [:]) as Map)
        if (!config.enabled) {
            log.warn 'Reference checksums are not verified because checksum.enabled is false'
            return
        }
        if (session.stubRun || ContainerInspectMode.active()) {
            log.debug 'Reference checksums are not verified in a run without real tasks'
            return
        }
        this.config = config
        process = new ChecksumProcess(session, config.stream)
    }

    @Override
    void onProcessCreate(TaskProcessor processor) {
        if (process == null) {
            return
        }
        if (ChecksumProcess.owns(processor) && process.requested) {
            process.configure(processor)
        }
        else if (ChecksumProcess.owns(processor)) {
            failure = new ChecksumException("The pipeline already has a process called ${ChecksumProcess.NAME}, which is what nf-checksum calls its own")
        }
        else {
            openProcesses.incrementAndGet()
        }
    }

    @Override
    void onFlowBegin() {
        orAbort {
            if (failure != null) {
                throw failure
            }
            if (process == null) {
                References.settle(session)
                return
            }
            references = References.start(session)
            references.warnings.each { log.warn it }
            references.reportUnlisted(config, session.params.toPlainMap(), session.baseDir)
            if (!references.empty) {
                verifier = new Verifier(session, process, references, config.checkCached)
                VERIFIERS.put(session, verifier)
            }
        }
    }

    @Override
    void onProcessTerminate(TaskProcessor processor) {
        if (process != null && !ChecksumProcess.owns(processor) && openProcesses.decrementAndGet() == 0) {
            verifier == null ? process.close() : verifier.close()
        }
    }

    @Override
    void onTaskCached(TaskEvent event) {
        if (verifier != null) {
            orAbort { verifier.cached(event.handler.task) }
        }
    }

    @Override
    void onTaskSubmit(TaskEvent event) {
        if (verifier != null) {
            orAbort { verifier.submitted(event.handler) }
        }
    }

    @Override
    void onTaskComplete(TaskEvent event) {
        if (verifier != null && ChecksumProcess.owns(event.handler.task.processor)) {
            orAbort { verifier.completed(event.handler) }
        }
    }

    @Override
    void onFlowComplete() {
        if (verifier == null) {
            return
        }
        final report = new ChecksumReport(references.all, session.runName)
        log.info report.toSummary(session.ansiLog && !System.getenv('NO_COLOR'))
        if (config.report) {
            report.write(config.report)
        }
    }

    /** Nextflow ignores most exceptions from an observer, which here would leave references unverified. */
    private void orAbort(Runnable body) {
        try {
            body.run()
        }
        catch (Throwable e) {
            final message = ChecksumException.of(e).message
            log.error message
            log.debug message, e
            session.abort(new ChecksumException(message, e))
        }
    }
}
