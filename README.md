# nf-checksum

[![CI](https://github.com/fulcrumgenomics/nf-checksum/actions/workflows/test.yml/badge.svg?branch=main)](https://github.com/fulcrumgenomics/nf-checksum/actions/workflows/test.yml?query=branch%3Amain)
[![Nextflow](https://img.shields.io/badge/Nextflow%20DSL2-%E2%89%A526.10.0-blue.svg)](https://www.nextflow.io/)
[![Java Versions](https://img.shields.io/badge/java-17_|_21-blue)](https://github.com/fulcrumgenomics/nf-checksum)

Verify the checksums of reference data once, just before the first task that needs it.

## Summary

Reference data is reused by many tasks and many samples, so a corrupt or swapped file can spoil a whole run.
This plugin checks each reference file against the checksum you expect, without changes to your workflow:

- **Just in time.** A reference is checked when the first task that needs it is ready to start. A reference that no task needs is never checked.
- **Once.** Each file is checked one time per run, no matter how many tasks and samples share it.
- **Out of the way.** The check is a small job on your own executor, not work on the head node. Only the tasks that need the reference wait for it, and the rest of the workflow carries on.
- **Strict.** A mismatch stops the run before any task reads the file, even when the workflow ignores errors. So does a check that cannot run.

## Get Started

Add the plugin to your Nextflow config, and give the checksum of each reference parameter:

```nextflow
plugins { id 'nf-checksum' }

checksum {
    params {
        genome = 'sha256:7fb8b3667e2c4886ef2a3fa67f7e7d44da1e5b8eb140679ae2ea58dc0a5abd2a'
        vep    = "${projectDir}/assets/vep/SHA256SUMS"
    }
}
```

Every run ends with a summary:

```console
❯ nextflow run main.nf --genome refs/genome.fa --vep refs/vep
...
Reference checksums: 4 verified, 1 not used
  ✔ genome.fa                             sha256:7fb8b3667e2c  verified in 14.2s
  ✔ 3 files from params.vep (SHA256SUMS)  sha256               verified in 1m 2s
  - dbsnp.vcf.gz                          md5:401b30e3b8b5     not used by any task, so not checked
```

A mismatch stops the run:

```console
❯ nextflow run main.nf --genome refs/genome.fa
...
ERROR ~ Reference checksum mismatch, so no task that needs this file was started:
  /data/refs/genome.fa
    expected: sha256:7fb8b3667e2c4886ef2a3fa67f7e7d44da1e5b8eb140679ae2ea58dc0a5abd2a
    computed: sha256:3685b7d1c5ca6ae3ed1a3dbb4b2ea7c4c4d4c7ff0b0a7d1e5a9f1b7fd1d3c1aa
```

## Examples

### Checksums

Write a checksum as `<algorithm>:<digest>`.
The algorithm is one of `md5`, `sha1`, `sha224`, `sha256`, `sha384`, `sha512` or `b2` (BLAKE2b), and you can leave it out when the length of the digest makes it clear.

Wherever a checksum goes, you can put the path of a checksum file such as `SHA256SUMS`, `MD5SUMS` or `genome.fa.md5` instead.
For a directory, each entry is the path of a file inside it.
For a single file, the entry with the same file name is used.
Both the GNU format and the BSD `--tag` format work, and lines that start with `#` are comments.

### By Path or by Checksum File

References that are not parameters can be given by path:

```nextflow
checksum {
    files = ['s3://my-bucket/dbsnp.vcf.gz': 'md5:401b30e3b8b5d629635a5c613cdb7919']
}
```

When a checksum file sits beside the data it describes, the checksum file is enough:

```nextflow
checksum {
    manifests = ['s3://my-bucket/GRCh38/SHA256SUMS']
}
```

### In the Parameter Schema

Checksums can live next to the parameters they belong to.
Add a `checksum` property to `nextflow_schema.json`, which [nf-schema](https://nextflow-io.github.io/nf-schema/) ignores:

```json
"genome": {
    "type": "string",
    "format": "file-path",
    "checksum": "sha256:7fb8b3667e2c4886ef2a3fa67f7e7d44da1e5b8eb140679ae2ea58dc0a5abd2a"
}
```

The path of a checksum file is relative to the project directory here.
A checksum in the config replaces the one in the schema, and `checksum.params.genome = false` turns it off.

### Overriding a Reference

A checksum belongs to the parameter, whether it is set in the config or the schema, so a run with a different `--genome` fails unless the checksum changes too.
Change both in a config file of your own, and pass it with `-c`:

```nextflow
params.genome = '/data/refs/other.fa'
checksum.params.genome = 'sha256:2f3eff5c6e462a4bcebbdf5f8a8833217acbbbb568707a62520c66482b11aad7'
```

To skip the check instead, set `checksum.params.genome = false`.

If users should be able to do this with command line options alone, a pipeline can give the checksum its own parameter:

```nextflow
params.genome_checksum = 'sha256:7fb8b3667e2c4886ef2a3fa67f7e7d44da1e5b8eb140679ae2ea58dc0a5abd2a'
checksum.params.genome = params.genome_checksum
```

Then a run needs `--genome_checksum` with the new checksum, or `--genome_checksum false` to skip the check.

### Resources for the Check

Each check is a task of the process `NF_CHECKSUM`, so configure it like any other:

```nextflow
process {
    withName: 'NF_CHECKSUM' {
        container = 'ubuntu:24.04'
        cpus = 4
    }
}
```

The task needs `bash` and the GNU coreutils program for the algorithm, such as `sha256sum`.
The files of one checksum file are checked by one task, in parallel when it has more than one CPU.

### All Settings

| Setting              | Default                | Description |
| ---                  | ---                    | --- |
| `checksum.enabled`   | `true`                 | Whether to verify references |
| `checksum.params`    |                        | Checksums by parameter name |
| `checksum.files`     |                        | Checksums by path |
| `checksum.manifests` |                        | Checksum files that sit beside the data they describe |
| `checksum.schema`    | `nextflow_schema.json` | The parameter schema to read, or `false` for none |
| `checksum.report`    |                        | Where to write a tab-separated report with the full expected and computed digest of every file |
| `checksum.stream`    | `true`                 | On AWS Batch without Fusion, stream S3 objects through the checksum program instead of copying them to disk |

## Good to Know

- Only `path` inputs are seen. A reference that a task receives as a string, or that a channel operator reads, is not checked.
- Files in a directory that the checksum file does not list are not checked.
- The check reads the reference itself. When an executor copies inputs to each task, those copies are not checked.
- Tasks from the cache of a resumed run do not run again, so they do not start a check.
- Tasks that waited for a check may be submitted one by one rather than as a [job array](https://www.nextflow.io/docs/latest/reference/process.html#array).
- Stub runs check nothing.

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

[Visit us at Fulcrum Genomics](https://www.fulcrumgenomics.com) to learn more about how we can power your Bioinformatics with nf-checksum and beyond.

<a href="mailto:contact@fulcrumgenomics.com?subject=[GitHub inquiry]"><img src="https://img.shields.io/badge/Email_us-%2338b44a.svg?&style=for-the-badge&logo=gmail&logoColor=white"/></a>
<a href="https://www.fulcrumgenomics.com"><img src="https://img.shields.io/badge/Visit_Us-%2326a8e0.svg?&style=for-the-badge&logo=wordpress&logoColor=white"/></a>
