package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import nextflow.util.Duration

import java.nio.file.Path

/** One file, the digest it must have, and what the run has found so far. */
@CompileStatic
class Reference {

    static enum Status { SKIPPED, NOT_USED, CACHED, CHECKING, VERIFIED, MISMATCHED, FAILED }

    final Path path
    final Digest expected
    final String source
    volatile Status status = Status.NOT_USED
    volatile String computed
    volatile Duration elapsed

    Reference(Path path, Digest expected, String source) {
        this.path = path
        this.expected = expected
        this.source = source
    }

    static String describe(List<Reference> references) {
        references.size() == 1 ? references.first().name : "${references.size()} files from ${references.first().setting}"
    }

    boolean isVerified() {
        status == Status.VERIFIED
    }

    boolean isUnchecked() {
        status == Status.NOT_USED || status == Status.CACHED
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
