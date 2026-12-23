![Banner for nf-checksum](.github/img/nf-checksum_banner.svg)

---

[![CI](https://github.com/fulcrumgenomics/nf-checksum/actions/workflows/test.yml/badge.svg?branch=main)](https://github.com/fulcrumgenomics/nf-checksum/actions/workflows/test.yml?query=branch%3Amain)
[![Nextflow](https://img.shields.io/badge/Nextflow%20DSL2-%E2%89%A526.10.0-blue.svg)](https://www.nextflow.io/)
[![Java Versions](https://img.shields.io/badge/java-17_–_26-blue)](https://github.com/fulcrumgenomics/nf-checksum)

Verify the checksums of your reference data before any Nextflow task uses it.

## Summary

Every reference is checked **just in time**, **once**, **out of the way**, and **strictly**.

## Get Started

Add the plugin to your Nextflow config, and give the checksum of a reference parameter:

```nextflow
plugins { id 'nf-checksum' }

checksum.params.genome = 'sha256:88de5c0293a5ab14cb14befc750572ee773f21061e5a34d87727dcfd394f36a2'
```

Now no task can take `params.genome` as a `path` input until the file is verified.

See [What Is Not Checked](#what-is-not-checked) for the limits.

## A Real World Example

Let's say you have the following Nextflow project:

#### Reference Genome (`refs/genome.fa`)

```text
>chr1
ACGTTGCATG
CCGATTAGGC
TTAGCCATCG
GGATCCA
```

#### Nextflow Config (`nextflow.config`)

```nextflow
plugins { id 'nf-checksum' }

params {
    genome          = "${projectDir}/refs/genome.fa"
    genome_checksum = 'sha256:88de5c0293a5ab14cb14befc750572ee773f21061e5a34d87727dcfd394f36a2'
}

checksum.params.genome = params.genome_checksum
```

#### Nextflow Script (`main.nf`)

```nextflow
process ALIGN {
    input:
    val(sample)
    path(genome)

    script:
    """
    echo "Aligning ${sample} to ${genome}"
    """
}

workflow {
    ALIGN(channel.of('tumor', 'normal'), file(params.genome))
}
```

Run it, and the genome is verified once before both samples are aligned:

```console
❯ nextflow run main.nf -ansi-log false
[5b/cc5785] Submitted process > NF_CHECKSUM (genome.fa)
[fb/2fb2d3] Submitted process > ALIGN (2)
[84/fe1ddb] Submitted process > ALIGN (1)
Reference checksums: 1 verified
  ✔ genome.fa  sha256:88de5c0293a5  verified in 7ms
```

Now damage the genome, and nothing is aligned:

```console
❯ echo GATTACA >> refs/genome.fa
❯ nextflow run main.nf -ansi-log false
[b9/99e859] Submitted process > NF_CHECKSUM (genome.fa)
ERROR ~ Reference checksum mismatch, so no task that needs this file was started:
  /home/me/project/refs/genome.fa
    expected: sha256:88de5c0293a5ab14cb14befc750572ee773f21061e5a34d87727dcfd394f36a2
    computed: sha256:b774c789b3c9f2b20d866290fac68a8729a110c693dfba3c67ecd0caffb4c21b
To use a different reference on purpose, change its checksum too: --genome_checksum
Reference checksums: 1 mismatched
  ✘ genome.fa  sha256:88de5c0293a5  mismatched, computed b774c789b3c9
```

## Changing a Reference

A new reference needs a new checksum, so give each one its own checksum parameter as above.

Then change the two together:

```bash
nextflow run main.nf \
    --genome refs/patched.fa \
    --genome_checksum sha256:b4c08b519ce22c22e2be1157199c30e115b32a525886762524b0abeec5aac338
```

Anyone who forgets the checksum is told which option to add:

```console
❯ nextflow run main.nf --genome refs/patched.fa
ERROR ~ Reference checksum mismatch, so no task that needs this file was started:
  refs/patched.fa
    expected: sha256:88de5c0293a5ab14cb14befc750572ee773f21061e5a34d87727dcfd394f36a2
    computed: sha256:b4c08b519ce22c22e2be1157199c30e115b32a525886762524b0abeec5aac338
To use a different reference on purpose, change its checksum too: --genome_checksum
```

To skip the check for one run, use `--genome_checksum false`.

In your own config file (`-c`), set `checksum.params.genome`, not `params.genome_checksum`.

#### Switching Between References

If you often switch between the same references, keep each one with its checksum in a profile:

```nextflow
profiles {
    original {
        params.genome = "${projectDir}/refs/genome.fa"
        checksum.params.genome = 'sha256:88de5c0293a5ab14cb14befc750572ee773f21061e5a34d87727dcfd394f36a2'
    }
    patched {
        params.genome = "${projectDir}/refs/patched.fa"
        checksum.params.genome = 'sha256:b4c08b519ce22c22e2be1157199c30e115b32a525886762524b0abeec5aac338'
    }
}
```

Then one option changes both:

```console
❯ nextflow run main.nf -profile patched -ansi-log false
[37/9b8c83] Submitted process > NF_CHECKSUM (patched.fa)
[c1/0b4d4f] Submitted process > ALIGN (1)
[39/28309b] Submitted process > ALIGN (2)
Reference checksums: 1 verified
  ✔ patched.fa  sha256:b4c08b519ce2  verified in 8ms
```

## More Examples

#### Directories

Check a whole directory with a checksum file, such as the one that came with your download:

```console
❯ cat assets/vep.SHA256SUMS
4e587d7d95f402afbae0797c16d617910d56844822bf53cd0db6eb80bb0c68c4  homo_sapiens.gz
03ca51b3d735c5d24fe37964acacedaf4c3642244133bd1c756c94e63a55c692  info.txt
fa986a4168b440004d4d8ae5b8572001bb0b79e333b1a7754954eddb894c71cd  synonyms.tsv
```

Use its path in place of a checksum, and one job checks every file that it lists:

```nextflow
params.vep = "${projectDir}/refs/vep"
checksum.params.vep = "${projectDir}/assets/vep.SHA256SUMS"
```

The run stops at once if the directory lacks a file from the list, even if no task needs it.

#### References Without a Parameter

Give the checksum by path:

```nextflow
checksum.files = ['s3://my-bucket/dbsnp.vcf.gz': 'md5:dea4a7a065c487b93fa96107e8947903']
```

Or give a checksum file that is stored next to the files it lists:

```nextflow
checksum.manifests = ['s3://my-bucket/GRCh38/SHA256SUMS']
```

#### Parameter Schema

If you use [nf-schema](https://nextflow-io.github.io/nf-schema/), checksums can go in `nextflow_schema.json` instead:

```json
"genome": {
    "type": "string",
    "format": "file-path",
    "checksum": "sha256:88de5c0293a5ab14cb14befc750572ee773f21061e5a34d87727dcfd394f36a2"
}
```

#### References Without a Checksum

With a parameter schema, one line lists the path parameters that have no checksum:

```console
❯ nextflow run main.nf -ansi-log false
WARN: No checksum for these path parameters: dbsnp, targets
```

The run goes on as usual, so you can ignore this. To hide a parameter that is not a reference:

```nextflow
checksum.params.targets = false
```

Set `checksum.unlisted` to `false` to turn this off, or to `'error'` to stop the run instead.

#### Proof of Each Check

Write a table with the expected and computed checksum of every reference beside your results:

```nextflow
checksum.report = "${params.outdir}/checksums.tsv"
```

It also has the time, job folder and run name of each check, and it is written even if the run fails.

Each run replaces the table, so put the time in its path to keep them all:

```nextflow
checksum.report = "${params.outdir}/checksums-${new Date().format('yyyyMMdd-HHmmss')}.tsv"
```

#### Your Own Table of References

Ask for the checksum that a file should have, wherever you configured it:

```nextflow
include { expectedChecksum } from 'plugin/nf-checksum'

workflow {
    channel.of(params.genome, params.dbsnp)
        .map { path ->
            def expected = expectedChecksum(path)
            expected ? "${path}\t${expected.algorithm}\t${expected.digest}" : "${path}\tnone\tnone"
        }
        .collectFile(name: 'references.tsv', seed: 'path\talgorithm\texpected', newLine: true, storeDir: params.outdir)
}
```

A file without a checksum gives `null`. For proof that a file was checked, use `checksum.report`.

#### Resumed Runs

A resumed run does not check a reference that only cached tasks used, and the summary says so. To check those too:

```nextflow
checksum.checkCached = true
```

A mismatch then stops the run, even if every task is cached.

New tasks only wait for the files that they need themselves, so some may finish before the run stops.

Each resumed run reads these files again, so it takes longer.

#### Containers and CPUs

Each check is a task called `NF_CHECKSUM`, so configure it like any other process:

```nextflow
process {
    withName: 'NF_CHECKSUM' {
        container = 'ubuntu:24.04'
        cpus = 4     // Files to check at once in each job
        maxForks = 2 // Jobs to run at once, which is 4 by default
    }
}
```

If jobs wait long in your queue, set `executor = 'local'` to run each check beside Nextflow.

A small file can wait behind large ones, so raise `maxForks` if your cluster has room for more jobs.

Tasks that wait for a check are submitted one by one, even if their process uses `array`.

## What Is Not Checked

<details>
<summary>Show the limits of a check</summary>

1. A file without a checksum, such as an index beside a genome, or a file in a directory that its checksum file does not list. The setting `checksum.unlisted` only reports parameters with a path `format` in the schema. It leaves out `outdir`, and any parameter with a `schema` of its own, such as a sample sheet.
2. A reference that a task takes as a string, or that a channel operator reads. Only `path` inputs are seen.
3. A reference that changes after its check in the same run.
4. A reference that only cached tasks used, unless `checksum.checkCached` is on. Even then, the check reads the file as it is now, not as it was when those tasks ran.
5. A file that a pipeline falls back to when its parameter is not set. The summary lists the parameter as not set.
6. A file that a directory only links to, unless it is listed by a path in that directory.
7. The copy of a reference that an executor makes for each task. The check reads the reference itself.
8. Anything in a stub run, in `nextflow inspect` or with `checksum.enabled = false`, where `checksum.unlisted` is off too.

</details>

## Configuration

This plugin supports the following Nextflow configuration:

```nextflow
checksum {
    enabled     = true                   // Set to false to skip every check
    params      = [:]                    // Checksums by parameter name
    files       = [:]                    // Checksums by path
    manifests   = []                     // Checksum files stored next to the files they list
    schema      = 'nextflow_schema.json' // Parameter schema to read, or false for none
    unlisted    = 'warn'                 // Or 'error' or false, for path parameters without a checksum
    checkCached = false                  // Set to true to also check what only cached tasks used
    report      = null                   // Path of a TSV report with every full checksum
    stream      = true                   // Stream files from S3 on AWS Batch, not via disk
}
```

Write `checksum.params.genome = ...` in full, rather than inside `checksum { }`.

There, Nextflow's older parser would set the pipeline's own `params.genome` and check nothing.

Checksums can be `md5`, `sha1`, `sha224`, `sha256`, `sha384`, `sha512`, or `b2` (BLAKE2b).

Give a BLAKE2b checksum file a name like `B2SUMS` or `genome.fa.b2`, or make it with `b2sum --tag`.

Otherwise it is read as SHA-512, and a good file is reported as a mismatch.

## Development and Testing

See the [contributing guide](./CONTRIBUTING.md) for more information.

## License

This plugin is published under the MIT license.
Copyright © 2026 Fulcrum Genomics LLC.

## Made by Fulcrum Genomics

<p>
<a href="https://fulcrumgenomics.com">
<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/logos/fulcrumgenomics-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset=".github/logos/fulcrumgenomics-light.svg">
  <img alt="Fulcrum Genomics" src=".github/logos/fulcrumgenomics-light.svg" height="100">
</picture>
</a>
</p>

[Visit us at Fulcrum Genomics](https://www.fulcrumgenomics.com) to learn how we can power your Bioinformatics.

<a href="mailto:contact@fulcrumgenomics.com?subject=[GitHub inquiry]"><img src="https://img.shields.io/badge/Email_us-%2338b44a.svg?&style=for-the-badge&logo=gmail&logoColor=white"/></a>
<a href="https://www.fulcrumgenomics.com"><img src="https://img.shields.io/badge/Visit_Us-%2326a8e0.svg?&style=for-the-badge&logo=wordpress&logoColor=white"/></a>
