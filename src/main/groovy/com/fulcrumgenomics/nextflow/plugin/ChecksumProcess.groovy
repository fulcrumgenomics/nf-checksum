package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileDynamic
import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import groovyx.gpars.dataflow.DataflowWriteChannel
import groovyx.gpars.dataflow.operator.PoisonPill
import nextflow.Session
import nextflow.executor.Executor
import nextflow.extension.CH
import nextflow.processor.ErrorStrategy
import nextflow.processor.TaskProcessor
import nextflow.processor.TaskRun
import nextflow.script.BaseScript
import nextflow.script.ProcessDef
import nextflow.script.ScriptLoaderFactory
import nextflow.script.ScriptMeta

import java.nio.file.Files
import java.nio.file.Path

/** The `NF_CHECKSUM` process, which joins the run when the first reference has to be checked. */
@Slf4j(category = 'nextflow.checksum')
@CompileStatic
class ChecksumProcess {

    static final String NAME = 'NF_CHECKSUM'

    private final Session session
    private final boolean stream
    private final ProcessDef definition
    private DataflowWriteChannel requests
    private Executor executor
    private int maxForks

    ChecksumProcess(Session session, boolean stream) {
        this.session = session
        this.stream = stream
        this.definition = load(session)
    }

    static boolean owns(TaskProcessor processor) {
        processor.name == NAME
    }

    boolean isRequested() {
        requests != null
    }

    /** Undo the settings for every process of a pipeline that would hide, skip or delay a check. */
    @CompileDynamic
    void configure(TaskProcessor processor) {
        processor.config.put('errorStrategy', ErrorStrategy.RETRY)
        processor.config.put('cache', false)
        processor.config.put('storeDir', null)
        processor.config.put('publishDir', [])
        processor.config.put('when', true)
        processor.closeProcess()
        executor = processor.executor
        maxForks = processor.maxForks ?: Integer.MAX_VALUE
    }

    /** How many jobs may run at once, which is known when the process has joined the run. */
    synchronized int getMaxJobs() {
        start()
        maxForks
    }

    /** Request one check, where a run that is already ending no longer stops the processes that join it. */
    synchronized void submit(int id, String label, List<Reference> references) {
        start()
        final download = stream && references.every { it.onS3 } ? downloadCommand(session.config, executor.name, executor.isFusionEnabled()) : ''
        requests.bind([id, label, references.first().expected.tool, download, references.collect { quote(it.uri) }, download ? [] : references*.path])
        if (session.cancelled || session.aborted) {
            close()
        }
    }

    private void start() {
        if (requests == null) {
            requests = CH.create()
            definition.run([requests] as Object[])
        }
    }

    synchronized void close() {
        requests?.bind(PoisonPill.instance)
    }

    /** The digest of each reference by its place in the job, with the `seconds` that they took and when they were `finished`. */
    static Map<String, String> results(TaskRun task) {
        task.workDir.resolve('digests.tsv').text.readLines().collectEntries { line -> line.tokenize('\t').with { [it[0], it[1]] } }
    }

    /** AWS Batch copies each S3 input to the disk of the job unless Fusion mounts it, so there it is worth streaming. */
    static String downloadCommand(Map config, String executorName, boolean fusion) {
        if (executorName != 'awsbatch' || fusion || config.navigate('aws.batch.platformType')?.toString()?.equalsIgnoreCase('fargate')) {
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
        final process = ScriptMeta.get(loader.script).getProcess(NAME)
        unlist(loader.script)
        process
    }

    /** Nextflow gives each script it loads the same class name, so it could report an error in the pipeline as one in this script. */
    @CompileDynamic
    private static void unlist(BaseScript script) {
        try {
            ScriptMeta.@REGISTRY.remove(script)
            ScriptMeta.addResolvedName(NAME)
        }
        catch (GroovyRuntimeException e) {
            log.debug("Errors in the pipeline may refer to the script of ${NAME}", e)
        }
    }
}
