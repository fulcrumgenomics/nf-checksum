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
NXF_VER=26.10.3 make test
```

To install the plugin for use in local workflows (_e.g._ not internet connected), execute the following:

```
make install
```

## How It Works

1. `ChecksumObserver` follows the run. It loads the expected checksums when the workflow starts and writes the summary when it ends.
2. `ChecksumLaunchGate` is a Nextflow `TaskCacheStrategy`, the extension point that decides whether each task is resumed or launched. It leaves that decision to the default strategy, but passes each launch to the `Verifier`.
3. `Verifier` compares the inputs of the task with the expected files. It launches the task at once, or holds it and requests a check.
4. `ChecksumProcess` adds the process in `src/main/resources/nf-checksum/main.nf` to the run at the first request.

Held tasks wait before submission rather than before publication, for two reasons.
They take up no slots in the queue, so they can never block the check they wait for.
And a task that read a corrupt file is never cached, so a later `-resume` cannot reuse its results.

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
