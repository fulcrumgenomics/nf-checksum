package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic

import java.nio.file.Files
import java.nio.file.Path
import java.util.regex.Pattern

/** A checksum file such as `SHA256SUMS` or `genome.fa.md5`, in the format of GNU coreutils or of BSD `--tag`. */
@CompileStatic
class SumsFile {

    private static final Pattern GNU = ~/^(\\?)([0-9A-Fa-f]{32,})\s+\*?(.+)$/
    private static final Pattern BSD = ~/^(\\?)([A-Za-z0-9-]+) ?\((.+)\) ?= ?([0-9A-Fa-f]+)$/
    private static final Pattern ALGORITHM = ~/(?i)(md5|sha-?(?:1|224|256|384|512)|blake2b|(?<![a-z0-9])b2(?=sum|[^a-z0-9]|$))/

    final String name
    final Map<String, Digest> entries

    private SumsFile(String name, Map<String, Digest> entries) {
        this.name = name
        this.entries = entries
    }

    static SumsFile read(Path path) {
        final String text
        try {
            text = new String(Files.readAllBytes(path), 'UTF-8')
        }
        catch (IOException e) {
            throw new ChecksumException("Could not read the checksum file ${path.toUriString()}: ${e.class.simpleName} ${e.message}", e)
        }
        parse(path.fileName.toString(), text)
    }

    static SumsFile parse(String name, String text) {
        final hint = ALGORITHM.matcher(name).with { it.find() ? it.group(1) : null }
        final entries = new LinkedHashMap<String, Digest>()
        text.readLines().eachWithIndex { String line, int index ->
            if (!line.trim() || line.startsWith('#')) {
                return
            }
            final entry = parseLine(line, hint, "${name} line ${index + 1}")
            final previous = entries.put(entry.v1, entry.v2)
            if (previous != null && previous != entry.v2) {
                throw new ChecksumException("Two different checksums for '${entry.v1}' in ${name}")
            }
        }
        if (!entries) {
            throw new ChecksumException("No checksums in ${name}")
        }
        new SumsFile(name, entries)
    }

    boolean lists(String fileName) {
        entries.keySet().any { it.tokenize('/').last() == fileName }
    }

    /** The digest of the one entry with this file name, in any directory. */
    Digest forFileName(String fileName) {
        final digests = entries.findAll { file, digest -> file.tokenize('/').last() == fileName }.values().unique(false)
        if (digests.size() != 1) {
            throw new ChecksumException("${digests ? 'More than one checksum' : 'No checksum'} for '${fileName}' in ${name}")
        }
        digests.first()
    }

    private static Tuple2<String, Digest> parseLine(String line, String hint, String where) {
        final gnu = GNU.matcher(line)
        if (gnu.matches()) {
            return new Tuple2(unescape(gnu.group(3), gnu.group(1)), located(where) { Digest.infer(gnu.group(2), hint) })
        }
        final bsd = BSD.matcher(line)
        if (bsd.matches()) {
            return new Tuple2(unescape(bsd.group(3), bsd.group(1)), located(where) { new Digest(bsd.group(2), bsd.group(4)) })
        }
        throw new ChecksumException("Expected '<checksum>  <file>' at ${where} but found: ${line}")
    }

    private static Digest located(String where, Closure<Digest> body) {
        try {
            body.call()
        }
        catch (ChecksumException e) {
            throw new ChecksumException("${e.message} (${where})", e)
        }
    }

    private static String unescape(String file, String escaped) {
        escaped ? file.replaceAll(/\\([\\nr])/) { List<String> found -> [n: '\n', r: '\r'].getOrDefault(found[1], '\\') } : file
    }
}
