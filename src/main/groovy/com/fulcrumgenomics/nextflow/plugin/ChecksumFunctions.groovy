package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import nextflow.Session
import nextflow.plugin.extension.Function
import nextflow.plugin.extension.PluginExtensionPoint
import nextflow.processor.TaskPath
import nextflow.script.dsl.Description

import java.nio.file.Path

/** The functions that a pipeline can include. */
@CompileStatic
class ChecksumFunctions extends PluginExtensionPoint {

    private Session session

    @Override
    protected void init(Session session) {
        this.session = session
    }

    @Function
    @Description('The `algorithm` and `digest` that a file is expected to have, whether or not it was checked, or `null` when nothing lists it.')
    Map<String, String> expectedChecksum(Object file) {
        try {
            if (isOfTask(file)) {
                throw new ChecksumException("Call expectedChecksum in the workflow rather than in a task, which has its own path for each file: ${file}")
            }
            final path = References.onePath(file)
            if (path == null) {
                throw new ChecksumException("expectedChecksum needs one path, but it was given: ${file}")
            }
            final expected = References.expected(session, path)
            expected == null ? null : [algorithm: expected.algorithm, digest: expected.hex]
        }
        catch (Throwable e) {
            throw new IllegalArgumentException(ChecksumException.of(e).message, e)
        }
    }

    /** A task has its own path for each input, so an answer to it could be about another file. */
    private boolean isOfTask(Object file) {
        file instanceof TaskPath || "${file}".contains("/stage-${session.uniqueId}/") || isInTask()
    }

    /** When a task fails, the handlers of the workflow run on its thread, but they are no part of the task. */
    private static boolean isInTask() {
        final callers = new Throwable().stackTrace*.className
        callers.any { it.startsWith('nextflow.processor.Task') || it.startsWith('nextflow.executor.') } && !callers.any { it.startsWith('nextflow.script.WorkflowMetadata') }
    }
}
