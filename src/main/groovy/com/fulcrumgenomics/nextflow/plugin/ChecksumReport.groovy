package com.fulcrumgenomics.nextflow.plugin

import com.fulcrumgenomics.nextflow.plugin.Reference.Status
import groovy.transform.CompileStatic
import groovy.transform.TupleConstructor
import groovy.util.logging.Slf4j
import nextflow.file.FileHelper

import java.nio.file.Files

/** What the run found for every configured reference. */
@Slf4j(category = 'nextflow.checksum')
@CompileStatic
@TupleConstructor
class ChecksumReport {

    private static final int SHORT_DIGEST = 12
    private static final String RESET = '\u001B[0m'
    private static final Map<Status, String> SYMBOLS = [
        (Status.VERIFIED): '✔', (Status.MISMATCHED): '✘', (Status.FAILED): '✘', (Status.CHECKING): '?', (Status.CACHED): '↺', (Status.NOT_USED): '-', (Status.SKIPPED): '-',
    ]
    private static final Map<Status, String> COLORS = [
        (Status.VERIFIED): '\u001B[32m', (Status.MISMATCHED): '\u001B[31m', (Status.FAILED): '\u001B[31m', (Status.CHECKING): '\u001B[33m', (Status.CACHED): '\u001B[36m', (Status.NOT_USED): '\u001B[2m', (Status.SKIPPED): '\u001B[33m',
    ]
    private static final Map<Status, String> COUNTED = [
        (Status.VERIFIED): 'verified', (Status.MISMATCHED): 'mismatched', (Status.FAILED): 'failed', (Status.CHECKING): 'unfinished', (Status.CACHED): 'cached', (Status.NOT_USED): 'not used', (Status.SKIPPED): 'skipped',
    ]

    final Collection<Reference> references
    final String runName

    String toTsv() {
        final header = ['source', 'path', 'algorithm', 'expected', 'computed', 'status', 'finished', 'work_dir', 'run_name'].join('\t')
        final rows = references.collect { [it.source, it.uri, it.expected?.algorithm ?: '', it.expected?.hex ?: '', it.computed ?: '', COUNTED[it.status].replace(' ', '_'), it.job?.finished ?: '', it.job?.workDir?.toUriString() ?: '', runName].join('\t') }
        ([header] + rows).join('\n') + '\n'
    }

    /** One line for each reference, but only one for all the files of a checksum file that have the same result. */
    String toSummary(boolean colored) {
        final rows = references
            .groupBy { [it.setting, it.status, it.status == Status.MISMATCHED ? it.uri : null] }
            .values()
            .collect { group -> new Tuple4<String, String, String, Status>(Reference.describe(group), digest(group), result(group), group.first().status) }
        final nameWidth = rows*.v1*.length().max()
        final digestWidth = rows*.v2*.length().max()
        final lines = rows.collect { row ->
            final line = "${SYMBOLS[row.v4]} ${row.v1.padRight(nameWidth)}  ${row.v2.padRight(digestWidth)}  ${row.v3}"
            colored ? "  ${COLORS[row.v4]}${line}${RESET}" : "  ${line}"
        }
        final counts = COUNTED.findResults { status, label ->
            final count = references.count { it.status == status }
            count ? "${count} ${label}" : null
        }
        "Reference checksums: ${counts.join(', ')}\n${lines.join('\n')}"
    }

    void write(String location) {
        try {
            final path = FileHelper.asPath(location).toAbsolutePath()
            Files.createDirectories(path.parent)
            path.text = toTsv()
        }
        catch (IOException e) {
            log.warn "Could not write the checksum report to ${location}: ${e.message}"
        }
    }

    private static String digest(List<Reference> group) {
        if (group.first().status == Status.SKIPPED) {
            return ''
        }
        final algorithms = group*.expected*.algorithm.unique().join(', ')
        group.size() == 1 ? "${algorithms}:${group.first().expected.hex.take(SHORT_DIGEST)}" : algorithms
    }

    private static String verified(List<Reference> group) {
        final jobs = group*.job*.id.unique().size()
        final others = group.first().job.files - group.size()
        if (jobs > 1) {
            return "verified by ${jobs} jobs"
        }
        "verified in ${group.first().job.elapsed}${others ? " with ${others} other file${others == 1 ? '' : 's'}" : ''}"
    }

    private static String result(List<Reference> group) {
        switch (group.first().status) {
            case Status.VERIFIED:
                return verified(group)
            case Status.MISMATCHED:
                return "mismatched, computed ${group.first().computed?.take(SHORT_DIGEST) ?: 'nothing'}"
            case Status.FAILED:
                return 'could not be checked'
            case Status.CHECKING:
                return 'the run ended before its check did'
            case Status.CACHED:
                return 'only used by cached tasks, so not checked in this run'
            case Status.SKIPPED:
                return 'skipped, because its checksum is false'
            default:
                return 'not used by any task, so not checked'
        }
    }
}
