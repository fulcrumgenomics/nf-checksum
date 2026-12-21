params.genome = null
params.annotations = null
params.annotate = true
params.samples = 2

process TRIM {
    input:
    val(sample)

    output:
    tuple val(sample), path("${sample}.fq")

    script:
    "echo ${sample} > ${sample}.fq"

    stub:
    "touch ${sample}.fq"
}

process ALIGN {
    publishDir 'results'

    input:
    tuple val(sample), path(reads)
    path(genome, stageAs: 'genome.fa')

    output:
    tuple val(sample), path("${sample}.bam")

    script:
    "cat ${reads} genome.fa > ${sample}.bam"

    stub:
    "touch ${sample}.bam"
}

process CALL {
    publishDir 'results'

    input:
    tuple val(sample), path(bam)
    path(genome, stageAs: 'genome.fa')

    output:
    tuple val(sample), path("${sample}.vcf")

    script:
    "cat ${bam} genome.fa > ${sample}.vcf"

    stub:
    "touch ${sample}.vcf"
}

process ANNOTATE {
    input:
    tuple val(sample), path(vcf)
    path(annotations, stageAs: 'annotations')

    output:
    path("${sample}.annotated.vcf")

    script:
    "cat ${vcf} annotations/*/* > ${sample}.annotated.vcf"

    stub:
    "touch ${sample}.annotated.vcf"
}

workflow {
    def genome = file(params.genome)
    TRIM(channel.of(1..(params.samples as Integer)).map { number -> "s${number}".toString() })
    ALIGN(TRIM.out, genome)
    CALL(ALIGN.out, genome)
    if (params.annotations && params.annotate.toString() != 'false') {
        ANNOTATE(CALL.out, file(params.annotations))
    }

    workflow.onComplete = {
        println "success=${workflow.success} errorMessage=${workflow.errorMessage?.readLines()?.first()}"
    }
}
