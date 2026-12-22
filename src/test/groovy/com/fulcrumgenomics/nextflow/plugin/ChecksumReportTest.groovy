package com.fulcrumgenomics.nextflow.plugin

import com.fulcrumgenomics.nextflow.plugin.Reference.Status
import nextflow.util.Duration
import spock.lang.Specification

import java.nio.file.Path

class ChecksumReportTest extends Specification {

    private static Reference reference(String path, String source, Status status, String computed = null, int job = 0, int files = 1) {
        final reference = new Reference(Path.of(path), status == Status.SKIPPED ? null : new Digest('md5', 'a' * 32), source)
        reference.status = status
        reference.computed = computed
        reference.job = computed ? new Reference.Job(job, files, Path.of('/work/ab/cdef'), Duration.of('14s'), '2026-12-21T18:30:00Z') : null
        reference
    }

    static final List<Reference> REFERENCES = [
        reference('/refs/genome.fa', 'params.genome', Status.VERIFIED, 'a' * 32),
        reference('/refs/vep/1', 'params.vep (MD5SUMS)', Status.VERIFIED, 'a' * 32, 1, 3),
        reference('/refs/vep/2', 'params.vep (MD5SUMS)', Status.VERIFIED, 'a' * 32, 1, 3),
        reference('/refs/vep/3', 'params.vep (MD5SUMS)', Status.MISMATCHED, 'b' * 32, 1, 3),
        reference('/refs/dbsnp.vcf', 'files', Status.CACHED),
        reference('/refs/cosmic.vcf', 'files', Status.NOT_USED),
        reference('/refs/bait.bed', 'params.baits', Status.SKIPPED),
    ]

    def 'files that several jobs checked have no single time'() {
        expect:
            new ChecksumReport((1..3).collect { reference("/refs/${it}", '/refs/SHA256SUMS', Status.VERIFIED, 'a' * 32, it) }, 'happy_euler').toSummary(false).readLines().last() ==
                '  ✔ 3 files from /refs/SHA256SUMS  md5  verified by 3 jobs'
    }

    def 'the summary has aligned columns and one row for files with the same result'() {
        expect:
            new ChecksumReport(REFERENCES, 'happy_euler').toSummary(false) == '''\
                Reference checksums: 3 verified, 1 mismatched, 1 cached, 1 not used, 1 skipped
                  ✔ genome.fa                          md5:aaaaaaaaaaaa  verified in 14s
                  ✔ 2 files from params.vep (MD5SUMS)  md5               verified in 14s with 1 other file
                  ✘ 3                                  md5:aaaaaaaaaaaa  mismatched, computed bbbbbbbbbbbb
                  ↺ dbsnp.vcf                          md5:aaaaaaaaaaaa  only used by cached tasks, so not checked in this run
                  - cosmic.vcf                         md5:aaaaaaaaaaaa  not used by any task, so not checked
                  - bait.bed                                             skipped, because its checksum is false'''.stripIndent()
    }

    def 'a path without a file name is in the summary as it is'() {
        expect:
            new ChecksumReport([reference('/', 'params.outdir', Status.SKIPPED)], 'happy_euler').toSummary(false).readLines().last() == '  - /    skipped, because its checksum is false'
    }

    def 'the summary is colored only on request'() {
        expect:
            new ChecksumReport(REFERENCES.take(1), 'happy_euler').toSummary(true).contains('\u001B[32m✔ genome.fa')
            !new ChecksumReport(REFERENCES, 'happy_euler').toSummary(false).contains('\u001B')
    }

    def 'the report has one complete row for each file'() {
        given:
            final rows = new ChecksumReport(REFERENCES, 'happy_euler').toTsv().readLines()*.split('\t', -1)
        expect:
            rows.size() == REFERENCES.size() + 1
            rows.every { it.length == 9 }
            rows[4] == ['params.vep (MD5SUMS)', '/refs/vep/3', 'md5', 'a' * 32, 'b' * 32, 'mismatched', '2026-12-21T18:30:00Z', '/work/ab/cdef', 'happy_euler'] as String[]
            rows[6] == ['files', '/refs/cosmic.vcf', 'md5', 'a' * 32, '', 'not_used', '', '', 'happy_euler'] as String[]
    }
}
