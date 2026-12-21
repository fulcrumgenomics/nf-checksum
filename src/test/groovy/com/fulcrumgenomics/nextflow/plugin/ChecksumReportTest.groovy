package com.fulcrumgenomics.nextflow.plugin

import com.fulcrumgenomics.nextflow.plugin.Reference.Status
import nextflow.util.Duration
import spock.lang.Specification

import java.nio.file.Path

class ChecksumReportTest extends Specification {

    private static Reference reference(String path, String source, Status status, String computed = null) {
        final reference = new Reference(Path.of(path), status == Status.SKIPPED ? null : new Digest('md5', 'a' * 32), source)
        reference.status = status
        reference.computed = computed
        reference.elapsed = computed ? Duration.of('14s') : null
        reference
    }

    static final List<Reference> REFERENCES = [
        reference('/refs/genome.fa', 'params.genome', Status.VERIFIED, 'a' * 32),
        reference('/refs/vep/1', 'params.vep (MD5SUMS)', Status.VERIFIED, 'a' * 32),
        reference('/refs/vep/2', 'params.vep (MD5SUMS)', Status.VERIFIED, 'a' * 32),
        reference('/refs/vep/3', 'params.vep (MD5SUMS)', Status.MISMATCHED, 'b' * 32),
        reference('/refs/dbsnp.vcf', 'files', Status.CACHED),
        reference('/refs/cosmic.vcf', 'files', Status.NOT_USED),
        reference('/refs/bait.bed', 'params.baits', Status.SKIPPED),
    ]

    def 'the summary has aligned columns and one row for files with the same result'() {
        expect:
            new ChecksumReport(REFERENCES).toSummary(false) == '''\
                Reference checksums: 3 verified, 1 mismatched, 1 cached, 1 not used, 1 skipped
                  ✔ genome.fa                          md5:aaaaaaaaaaaa  verified in 14s
                  ✔ 2 files from params.vep (MD5SUMS)  md5               verified in 14s
                  ✘ 3                                  md5:aaaaaaaaaaaa  mismatched, computed bbbbbbbbbbbb
                  ↺ dbsnp.vcf                          md5:aaaaaaaaaaaa  only used by cached tasks, so not checked in this run
                  - cosmic.vcf                         md5:aaaaaaaaaaaa  not used by any task, so not checked
                  - bait.bed                                             skipped, because its checksum is false'''.stripIndent()
    }

    def 'the summary is colored only on request'() {
        expect:
            new ChecksumReport(REFERENCES.take(1)).toSummary(true).contains('\u001B[32m✔ genome.fa')
            !new ChecksumReport(REFERENCES).toSummary(false).contains('\u001B')
    }

    def 'the report has one complete row for each file'() {
        given:
            final rows = new ChecksumReport(REFERENCES).toTsv().readLines()*.split('\t', -1)
        expect:
            rows.size() == REFERENCES.size() + 1
            rows.every { it.length == 6 }
            rows[4] == ['params.vep (MD5SUMS)', '/refs/vep/3', 'md5', 'a' * 32, 'b' * 32, 'mismatched'] as String[]
    }
}
