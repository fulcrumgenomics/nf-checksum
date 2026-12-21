package com.fulcrumgenomics.nextflow.plugin

import spock.lang.Specification

class DigestTest extends Specification {

    def 'a digest gives the algorithm by prefix or by length'() {
        expect:
            Digest.parse(spec).toString() == expected
        where:
            spec                              || expected
            'a' * 32                          || 'md5:' + 'a' * 32
            'a' * 40                          || 'sha1:' + 'a' * 40
            'a' * 56                          || 'sha224:' + 'a' * 56
            'a' * 64                          || 'sha256:' + 'a' * 64
            'a' * 96                          || 'sha384:' + 'a' * 96
            'a' * 128                         || 'sha512:' + 'a' * 128
            'b2:' + 'a' * 128                 || 'b2:' + 'a' * 128
            'BLAKE2b:' + 'a' * 128            || 'b2:' + 'a' * 128
            'SHA-256:' + 'AB' * 32            || 'sha256:' + 'ab' * 32
            'md5: ' + 'a' * 32                || 'md5:' + 'a' * 32
    }

    def 'an invalid digest is an error that says what is wrong'() {
        when:
            Digest.parse(spec)
        then:
            final error = thrown(ChecksumException)
            error.message.contains(reason)
        where:
            spec                   || reason
            'sha256:' + 'a' * 63   || 'which has 64 hexadecimal digits'
            'md5:' + 'g' * 32      || 'Not a valid md5 checksum'
            'crc32:abcdef01'       || "Unknown checksum algorithm 'crc32'"
            'a' * 33               || 'No checksum algorithm has a digest of 33'
    }

    def 'a setting is either a digest or the path of a checksum file'() {
        expect:
            Digest.isDigest(spec) == expected
        where:
            spec                           || expected
            'sha256:' + 'a' * 64           || true
            'sha256:not-a-digest'          || true
            'a' * 32                       || true
            'SHA256SUMS'                   || false
            'refs/MD5SUMS'                 || false
            '/refs/SHA256SUMS'             || false
            's3://bucket/SHA256SUMS'       || false
            'https://example.org/MD5SUMS'  || false
    }

    def 'the program is the one from coreutils'() {
        expect:
            Digest.parse('b2:' + 'a' * 128).tool == 'b2sum'
            Digest.parse('a' * 32).tool == 'md5sum'
    }
}
