package com.fulcrumgenomics.nextflow.plugin

import nextflow.Session
import nextflow.script.ScriptMeta
import spock.lang.Specification

class ChecksumProcessTest extends Specification {

    def 'only AWS Batch without Fusion streams from S3'() {
        expect:
            ChecksumProcess.downloadCommand(config, executor, fusion) == expected
        where:
            executor   | fusion | config                                                            || expected
            'awsbatch' | false  | [:]                                                               || 'aws s3 cp --only-show-errors'
            'awsbatch' | false  | [aws: [region: 'us-east-1', batch: [cliPath: '/opt/bin/aws']]]     || '/opt/bin/aws --region us-east-1 s3 cp --only-show-errors'
            'awsbatch' | false  | [aws: [client: [requesterPays: true]]]                            || 'aws s3 cp --only-show-errors --request-payer requester'
            'awsbatch' | true   | [:]                                                               || ''
            'slurm'    | false  | [:]                                                               || ''
    }

    def 'quoting survives any file name'() {
        expect:
            ['bash', '-c', "printf %s ${ChecksumProcess.quote(name)}"].execute().text == name
        where:
            name << ['plain.fa', "it's a \$ref `x`.fa", 'a"b\\c.fa']
    }

    def 'references are not streamed on Fargate, where Nextflow does not use the aws command'() {
        expect:
            ChecksumProcess.downloadCommand([aws: [batch: [platformType: type]]], 'awsbatch', false) == command
        where:
            type      || command
            'fargate' || ''
            'ec2'     || 'aws s3 cp --only-show-errors'
    }

    def 'Nextflow cannot mistake the script of the check for the script of the pipeline'() {
        given:
            ScriptMeta.reset()
        when:
            new ChecksumProcess(new Session(), true)
        then:
            ScriptMeta.allScriptNames().isEmpty()
    }
}
