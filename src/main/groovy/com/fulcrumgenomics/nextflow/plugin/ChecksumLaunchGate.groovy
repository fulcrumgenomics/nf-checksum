package com.fulcrumgenomics.nextflow.plugin

import com.google.common.hash.HashCode
import groovy.transform.CompileStatic
import groovy.transform.TupleConstructor
import nextflow.Session
import nextflow.plugin.Plugins
import nextflow.plugin.Priority
import nextflow.processor.DefaultTaskCacheStrategy
import nextflow.processor.TaskCacheStrategy
import nextflow.processor.TaskEntry
import nextflow.processor.TaskResolver
import nextflow.processor.TaskRun

import java.nio.file.Path

/** Resolves each task with the strategy that would otherwise apply, and puts the verifier in front of its launch. */
@CompileStatic
@Priority(-100)
class ChecksumLaunchGate implements TaskCacheStrategy {

    @Override
    boolean isEnabled(Session session) {
        ChecksumObserver.verifierOf(session) != null
    }

    @Override
    void resolve(TaskRun task, HashCode hash, boolean tryCache, TaskResolver resolver) {
        final session = task.processor.session
        final TaskCacheStrategy next = Plugins.getPriorityExtensions(TaskCacheStrategy).find { !(it instanceof ChecksumLaunchGate) && it.isEnabled(session) } ?: new DefaultTaskCacheStrategy()
        next.resolve(task, hash, tryCache, new GatedResolver(resolver, ChecksumObserver.verifierOf(session)))
    }

    @TupleConstructor
    private static class GatedResolver implements TaskResolver {

        final TaskResolver target
        final Verifier verifier

        @Override
        TaskEntry entry(HashCode key) {
            target.entry(key)
        }

        @Override
        boolean resume(TaskRun task, HashCode key, Path workDir, TaskEntry entry) {
            target.resume(task, key, workDir, entry)
        }

        @Override
        void launch(TaskRun task, HashCode key, Path workDir) {
            verifier.admit(task) { target.launch(task, key, workDir) }
        }

        @Override
        Path workDirFor(HashCode key) {
            target.workDirFor(key)
        }
    }
}
