package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import groovy.transform.TupleConstructor
import nextflow.util.Duration

import java.nio.file.Path

/** One file, the digest it must have, and what the run has found so far. */
@CompileStatic
class Reference {

    static enum Status { SKIPPED, NOT_USED, CACHED, CHECKING, VERIFIED, MISMATCHED, FAILED }

    /** The job that checked a reference, perhaps with others. */
    @TupleConstructor
    static class Job {
        final int id
        final int files
        final Path workDir
        final Duration elapsed
        final String finished
    }

    final Path path
    final Digest expected
    final String source
    volatile Status status = Status.NOT_USED
    volatile String computed
    volatile Job job

    Reference(Path path, Digest expected, String source) {
        this.path = path
        this.expected = expected
        this.source = source
    }

    static String describe(List<Reference> references) {
        if (references.size() == 1) {
            return references.first().name
        }
        final settings = references*.setting.unique()
        "${references.size()} files${settings.size() == 1 ? " from ${settings.first()}" : ''}"
    }

    boolean isVerified() {
        status == Status.VERIFIED
    }

    boolean isUnchecked() {
        status == Status.NOT_USED || status == Status.CACHED
    }

    boolean isOnS3() {
        uri.startsWith('s3://')
    }

    /** What this reference is configured by, which is shared by the files of one checksum file. */
    String getSetting() {
        source == 'files' ? uri : source
    }

    String getName() {
        path.fileName.toString()
    }

    String getUri() {
        path.toUriString()
    }
}
