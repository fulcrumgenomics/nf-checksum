# Development and Testing

## Testing the Plugin Locally

Execute the following to compile the plugin and run every test:

```
make test
```

The tests in `PipelineTest` run small pipelines with the built plugin and a real Nextflow, several at a time.
They are skipped when `nextflow` is not on the `PATH`, and they run offline, so download the version of Nextflow they use first:

```bash
NXF_VER=26.10.0 nextflow info
```

Set `NXF_VER` to test with another version:

```bash
NXF_VER=26.10.9 make test
```

Set `TEST_JAVA` to run the tests and their pipelines on another Java that you have installed.
Gradle itself still needs Java 17:

```bash
TEST_JAVA=25 make test
```

## Testing on AWS Batch

Execute the following to test the plugin with real jobs on AWS Batch and real references in S3:

```
make e2e
```

The script `scripts/e2e.sh` uses your default AWS credentials to create an S3 bucket and a small Batch queue.
It deletes every resource when it ends, and fails if any is left behind.

## Testing on Slurm

Build the plugin with `./gradlew stagePlugin` and copy this directory to the cluster.
Then submit the test from there as a job, which submits small jobs of its own:

```bash
sbatch --account=<account> --time=2:00:00 --mem=8G --cpus-per-task=4 \
    --wrap 'bash scripts/e2e-slurm.sh'
```

See the top of `scripts/e2e-slurm.sh` for its settings, such as an Apptainer image for the jobs.

## Installing the Plugin Locally

To install the plugin for use in local workflows (_e.g._ not internet connected), execute the following:

```
make install
```

## How It Works

1. `ChecksumObserver` follows the run. It loads the expected checksums before the first task and writes the summary when the run ends.
2. `ChecksumLaunchGate` is a Nextflow `TaskCacheStrategy`, the extension point that decides whether each task is resumed or launched. It leaves that decision to the default strategy, but passes each launch to the `Verifier`.
3. `Verifier` compares the inputs of the task, and the image file that it runs in, with the expected files. It launches the task at once, or holds it and requests a check.
4. `ChecksumProcess` adds the process in `src/main/resources/nf-checksum/main.nf` to the run at the first request.
5. The class `ChecksumFunctions` has the function `expectedChecksum`, which a pipeline can call before the check starts, but not from a task, which has its own path for each file. The checksums are read again for each call until the script has run, and once more for the check. The run stops if an earlier answer is no longer true by then.

Held tasks wait before submission rather than before publication, for two reasons.
They take up no slots in the queue, so they can never block the check they wait for.
And no task runs on a corrupt file, so there are no bad results for a later `-resume` to reuse.
Results from before a checksum was added are still reused, and the summary then says that the file was not checked.

When a check fails, Nextflow may exit before a slow scheduler has answered, which can leave a job in the queue.
Such a job only uses references that were verified.

## What Is Not Checked

- References that a task takes as a string, or that a channel operator reads. Only `path` inputs and the image file of a task are seen.
- Images that are not files, such as those of Docker.
- The copy of a reference that an executor makes for each task. The check reads the reference itself.
- References that only cached tasks used, since those tasks do not run again.
- Files in a directory that its checksum file does not list.
- A file that a pipeline falls back to when its parameter is not set. The summary lists the parameter as not set.
- References whose parameter has no path `format` in the schema, even with `checksum.unlisted`. It also leaves out `outdir`, and any parameter with a `schema` of its own, such as a sample sheet.
- Anything in a stub run or with `checksum.enabled = false`, where `checksum.unlisted` is off too.
- Files that a directory only links to, unless they are listed by a path in that directory.

## Using the Plugin Locally

Test your changes to the plugin on a Nextflow script like:

```bash
nextflow run <script.nf> -plugins nf-checksum@#.#.#
```

## Publishing to GitHub

Read and follow the official documentation on setting up your environment for [plugin release](https://nextflow.io/docs/latest/guides/gradle-plugin.html#publishing-a-plugin).

After bumping the version of the plugin in the file [`build.gradle`](./build.gradle) and making a GitHub Release, execute the following:

```
make release
```
