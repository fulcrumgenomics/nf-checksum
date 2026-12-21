package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import groovy.transform.EqualsAndHashCode

/** An algorithm and a hexadecimal digest, such as `sha256:9f86d08...`. */
@CompileStatic
@EqualsAndHashCode
class Digest {

    private static final Map<String, Integer> HEX_LENGTHS = [md5: 32, sha1: 40, sha224: 56, sha256: 64, sha384: 96, sha512: 128, b2: 128]

    final String algorithm
    final String hex

    Digest(String algorithm, String hex) {
        this.algorithm = canonical(algorithm)
        this.hex = hex.toLowerCase()
        final length = HEX_LENGTHS[this.algorithm]
        if (length == null) {
            throw new ChecksumException("Unknown checksum algorithm '${algorithm}'; use one of ${HEX_LENGTHS.keySet().join(', ')}")
        }
        if (this.hex.length() != length || !(this.hex ==~ /[0-9a-f]+/)) {
            throw new ChecksumException("Not a valid ${this.algorithm} checksum, which has ${length} hexadecimal digits: '${hex}'")
        }
    }

    /** Whether a setting is written as a digest rather than as the path of a checksum file. */
    static boolean isDigest(String spec) {
        spec ==~ /[A-Za-z0-9-]+:(?!\/).*/ || spec ==~ /[0-9A-Fa-f]{16,}/
    }

    /** Parse `<algorithm>:<hex>`, or bare hex whose length gives the algorithm. */
    static Digest parse(String spec) {
        final colon = spec.indexOf(':')
        colon < 0 ? infer(spec) : new Digest(spec.substring(0, colon), spec.substring(colon + 1).trim())
    }

    /** Find the algorithm from the digest's length, where the hint decides between algorithms of equal length. */
    static Digest infer(String hex, String hint = null) {
        final candidates = HEX_LENGTHS.findAll { algorithm, length -> length == hex.length() }.keySet()
        if (!candidates) {
            throw new ChecksumException("No checksum algorithm has a digest of ${hex.length()} hexadecimal digits: '${hex}'")
        }
        final hinted = hint == null ? null : canonical(hint)
        new Digest(hinted in candidates ? hinted : candidates.first(), hex)
    }

    private static String canonical(String algorithm) {
        final plain = algorithm.toLowerCase().replace('-', '')
        plain in ['blake2', 'blake2b'] ? 'b2' : plain
    }

    String getTool() {
        "${algorithm}sum"
    }

    String toString() {
        "${algorithm}:${hex}"
    }
}
