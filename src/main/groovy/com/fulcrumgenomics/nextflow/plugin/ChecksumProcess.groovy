package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import groovyx.gpars.dataflow.DataflowWriteChannel
import groovyx.gpars.dataflow.operator.PoisonPill
import nextflow.Session
import nextflow.executor.Executor
import nextflow.extension.CH
import nextflow.processor.ErrorStrategy
import nextflow.processor.TaskProcessor
import nextflow.processor.TaskRun
import nextflow.script.ProcessDef
import nextflow.script.ScriptLoaderFactory
import nextflow.script.ScriptMeta

import java.nio.file.Files
import java.nio.file.Path

/** The `NF_CHECKSUM` process, which joins the run when the first reference has to be checked. */
@CompileStatic
class ChecksumProcess {

    static final String NAME = 'NF_CHECKSUM'

    private final Session session
    private final boolean stream
    private final ProcessDef definition
    private DataflowWriteChannel requests
    private Executor executor

    ChecksumProcess(Session session, boolean stream) {
        this.session = session
        this.stream = stream
        this.definition = load(session)
    }

    static boolean owns(TaskProcessor processor) {
        processor.name == NAME
    }

    /** A mismatch or a failed check must stop the run, whatever `errorStrategy` the pipeline sets for its processes. */
    void configure(TaskProcessor processor) {
        processor.config.put('errorStrategy', ErrorStrategy.RETRY)
        executor = processor.executor
    }

    void submit(int id, String label, List<Reference> references) {
        if (requests == null) {
            requests = CH.create()
            definition.run([requests] as Object[])
        }
        final download = stream && references.every { it.uri.startsWith('s3://') } ? downloadCommand(session.config, executor.name, executor.isFusionEnabled()) : ''
        requests.bind([id, label, references.first().expected.tool, download, references.collect { quote(it.uri) }, download ? [] : references*.path])
    }

    void close() {
        requests?.bind(PoisonPill.instance)
    }

    /** The digest of each reference in the order submitted, or null for one that is missing from the output. */
    static List<String> digests(TaskRun task, int size) {
        final digests = task.workDir.resolve('digests.tsv').text.readLines().collectEntries { line -> line.tokenize('\t').with { [it[0], it[1]] } }
        (0..<size).collect { index -> digests[index.toString()] as String }
    }

    /** AWS Batch copies each S3 input to the disk of the job unless Fusion mounts it, so there it is worth streaming. */
    static String downloadCommand(Map config, String executorName, boolean fusion) {
        if (executorName != 'awsbatch' || fusion) {
            return ''
        }
        final cli = config.navigate('aws.batch.cliPath') ?: 'aws'
        final region = config.navigate('aws.region')
        final payer = config.navigate('aws.client.requesterPays') ? ' --request-payer requester' : ''
        "${cli}${region ? " --region ${region}" : ''} s3 cp --only-show-errors${payer}"
    }

    static String quote(String text) {
        "'" + text.replace("'", "'\\''") + "'"
    }

    private static ProcessDef load(Session session) {
        final Path dir = Files.createTempDirectory('nf-checksum-')
        final Path file = dir.resolve('main.nf')
        dir.toFile().deleteOnExit()
        file.toFile().deleteOnExit()
        file.text = ChecksumProcess.getResourceAsStream('/nf-checksum/main.nf').getText('UTF-8')
        final loader = ScriptLoaderFactory.create(session).setModule(true).parse(file)
        loader.runScript()
        ScriptMeta.get(loader.script).getProcess(NAME)
    }
}
