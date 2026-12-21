package com.fulcrumgenomics.nextflow.plugin

import spock.lang.Specification

class SumsFileTest extends Specification {

    static final String A = 'a' * 64
    static final String B = 'b' * 64

    def 'each line format gives its file and digest'() {
        expect:
            SumsFile.parse('SHA256SUMS', line).entries == [(file): new Digest('sha256', A)]
        where:
            line                                  || file
            "${A}  genome.fa"                     || 'genome.fa'
            "${A} *genome.fa"                     || 'genome.fa'
            "${A}\tgenome.fa"                     || 'genome.fa'
            "${A}  dir/my genome.fa"              || 'dir/my genome.fa'
            "${A}  genome.fa\r\n"                 || 'genome.fa'
            "SHA256 (genome.fa) = ${A}"           || 'genome.fa'
            "SHA256 (a (b).fa) = ${A}"            || 'a (b).fa'
            "\\${A}  back\\\\slash\\nline.fa"     || 'back\\slash\nline.fa'
    }

    def 'comments and blank lines are skipped'() {
        expect:
            SumsFile.parse('SHA256SUMS', "# made by hand\n\n${A}  a\n${B}  b\n").entries.keySet() as List == ['a', 'b']
    }

    def 'the name of the file decides between algorithms of equal length'() {
        expect:
            SumsFile.parse(name, "${'a' * length}  genome.fa").entries['genome.fa'].algorithm == algorithm
        where:
            name             | length || algorithm
            'B2SUMS'         | 128    || 'b2'
            'SHA512SUMS'     | 128    || 'sha512'
            'CHECKSUMS'      | 128    || 'sha512'
            'genome.fa.md5'  | 32     || 'md5'
            'sha256sums.txt' | 32     || 'md5'
    }

    def 'a line that is not a checksum is an error, not skipped'() {
        when:
            SumsFile.parse('SHA256SUMS', "${A}  a\nnonsense\n")
        then:
            final error = thrown(ChecksumException)
            error.message == "Expected '<checksum>  <file>' at SHA256SUMS line 2 but found: nonsense"
    }

    def 'an empty file, a truncated digest and a contradiction are errors'() {
        when:
            SumsFile.parse('SHA256SUMS', text)
        then:
            final error = thrown(ChecksumException)
            error.message.contains(reason)
        where:
            text                    || reason
            '# nothing\n'           || 'No checksums in SHA256SUMS'
            "${'a' * 63}  a"        || '(SHA256SUMS line 1)'
            "${A}  a\n${B}  a"      || "Two different checksums for 'a'"
    }

    def 'a single file is found by its name in any directory'() {
        given:
            final sums = SumsFile.parse('SHA256SUMS', "${A}  ./GRCh38/genome.fa\n${B}  x/dup\n${A}  y/dup")
        expect:
            sums.forFileName('genome.fa').hex == A
        when:
            sums.forFileName('dup')
        then:
            final ambiguous = thrown(ChecksumException)
            ambiguous.message == "More than one checksum for 'dup' in SHA256SUMS"
        when:
            sums.forFileName('other.fa')
        then:
            final missing = thrown(ChecksumException)
            missing.message == "No checksum for 'other.fa' in SHA256SUMS"
    }

    def 'the file name decides between SHA-512 and BLAKE2'() {
        expect:
            SumsFile.parse(name, "${'a' * 128}  x\n").entries.x.algorithm == algorithm
        where:
            name                     || algorithm
            'dbSNP_db2024.sha512'    || 'sha512'
            'db2024.txt'             || 'sha512'
            'B2SUMS'                 || 'b2'
            'genome.fa.b2'           || 'b2'
            'genome.blake2b'         || 'b2'
    }
}
