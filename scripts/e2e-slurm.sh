#!/usr/bin/env bash
# End-to-end test for nf-checksum on a real Slurm cluster.
#
# Runs the test pipeline as Slurm jobs, and asserts that good references are
# verified before the tasks that need them, that a resumed run checks nothing
# again, that job arrays do not block the check, and that a genome that does not
# match, or that the jobs cannot read, fails the run before any task that needs
# it is submitted. It needs no internet, so it can run on a compute node.
#
# Requires: java, nextflow, sha256sum, and the plugin from `./gradlew stagePlugin`
# in build/test-plugins.
#
# Run from the root of the repository, as a job of its own:
#   sbatch --account=<account> --time=2:00:00 --mem=8G --cpus-per-task=4 --wrap 'bash scripts/e2e-slurm.sh'
#
# Environment overrides:
#   NXF_VER         Nextflow version (default: 26.10.0)
#   E2E_ACCOUNT     Slurm account for the jobs (default: the account of this job, if any)
#   E2E_IMAGE       Apptainer image for the jobs, with bash and coreutils (default: none)
#   E2E_DIR         Directory on a shared filesystem for the runs (default: $SCRATCH, else here)
#   E2E_GENOME_MB   Size of the test genome (default: 1000)

set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PLUGINS="$REPO/build/test-plugins"
ACCOUNT="${E2E_ACCOUNT:-${SLURM_JOB_ACCOUNT:-}}"
IMAGE="${E2E_IMAGE:-}"
WORK="$(mktemp -d "${E2E_DIR:-${SCRATCH:-$PWD}}/nf-checksum-e2e.XXXXXX")"
export NXF_VER="${NXF_VER:-26.10.0}" NXF_OFFLINE=true NXF_ANSI_LOG=false NXF_AGENT_MODE=false NXF_PLUGINS_DIR="$PLUGINS"

log() { printf '[e2e] %s\n' "$*" >&2; }
die() { printf '[e2e] FAIL: %s\n[e2e] the runs are in %s\n' "$*" "$WORK" >&2; exit 1; }

for tool in java nextflow sbatch squeue sha256sum; do
  command -v "$tool" >/dev/null 2>&1 || die "'$tool' not found on PATH"
done
PLUGIN="$(cd "$PLUGINS" 2>/dev/null && echo nf-checksum-*)" || true
[[ -d "$PLUGINS/$PLUGIN" ]] || die "no plugin in $PLUGINS; run ./gradlew stagePlugin first"

mkdir -p "$WORK/refs/good" "$WORK/refs/bad" "$WORK/refs/denied" "$WORK/refs/vep/116"
head -c "$((${E2E_GENOME_MB:-1000} * 1000000))" /dev/urandom >"$WORK/refs/good/genome.fa"
cat "$WORK/refs/good/genome.fa" - <<<"x" >"$WORK/refs/bad/genome.fa"
head -c 1000 "$WORK/refs/good/genome.fa" >"$WORK/refs/denied/genome.fa"
for name in info.txt "with space.txt" "it's quoted.txt" synonyms.tsv; do
  printf '%s\n' "$name" >"$WORK/refs/vep/116/$name"
done
(cd "$WORK/refs/vep" && find 116 -type f -exec sha256sum {} + >"$WORK/SHA256SUMS")
DIGEST="$(sha256sum <"$WORK/refs/good/genome.fa" | cut -d' ' -f1)"
chmod 000 "$WORK/refs/denied/genome.fa"

CONTAINER=""
if [[ -n "$IMAGE" ]]; then
  CONTAINER="process.container = '$IMAGE'
apptainer.enabled = true
apptainer.autoMounts = true"
fi

# Run the test pipeline in a directory of its own with the genome under refs/<genome>, and record its exit code.
run() {
  local name="$1" genome="$2" extra="$3"
  shift 3
  mkdir -p "$WORK/$name"
  cat >"$WORK/$name/nextflow.config" <<EOF
plugins { id '${PLUGIN/nf-checksum-/nf-checksum@}' }
process {
    executor = 'slurm'
    clusterOptions = '${ACCOUNT:+--account=$ACCOUNT}'
    cpus = 1
    memory = '4 GB'
    time = '15m'
    $extra
    withName: 'NF_CHECKSUM' { cpus = 4 }
}
$CONTAINER
checksum {
    params {
        genome = 'sha256:$DIGEST'
        annotations = '$WORK/SHA256SUMS'
    }
    report = 'checksums.tsv'
}
EOF
  (
    cd "$WORK/$name"
    code=0
    nextflow run "$REPO/src/test/resources/pipeline/main.nf" --genome "$WORK/refs/$genome/genome.fa" "$@" >out.txt 2>&1 || code=$?
    echo "$code" >exit.txt
  )
  log "run '$name' exited with $(cat "$WORK/$name/exit.txt")"
}

submitted() {
  grep -cE "Submitted process > $2( |\$)" "$WORK/$1/.nextflow.log" || true
}

line_of() {
  { grep -nE "$2" "$WORK/$1/.nextflow.log" || true; } | head -1 | cut -d: -f1
}

expect() {
  local description="$1"
  shift
  "$@" || die "$description"
  log "ok: $description"
}

verifies() {
  local name="$1"
  expect "[$name] the run succeeds" test "$(cat "$WORK/$name/exit.txt")" = 0
  expect "[$name] each reference is checked by one job" test "$(submitted "$name" NF_CHECKSUM)" = 2
  expect "[$name] all five files are verified" test "$(cut -f6 "$WORK/$name/checksums.tsv" | grep -c '^verified$')" = 5
  expect "[$name] the genome is verified before it is used" test \
    "$(line_of "$name" 'Task completed.*name: NF_CHECKSUM \(genome\.fa\)')" -lt "$(line_of "$name" 'Submitted process > ALIGN')"
}

fails_before_use() {
  local name="$1"
  expect "[$name] the run fails" test "$(cat "$WORK/$name/exit.txt")" != 0
  expect "[$name] tasks that need no reference still run" test "$(submitted "$name" TRIM)" = 2
  expect "[$name] no task that needs the genome is submitted" test "$(submitted "$name" ALIGN)" = 0
}

log "running good references, job arrays, a mismatch and an unreadable genome at once in $WORK"
run good good "" --annotations "$WORK/refs/vep" &
run arrays good "array = 5" --annotations "$WORK/refs/vep" &
run bad bad "" &
run denied denied "" &
wait
verifies good
verifies arrays
fails_before_use bad
expect "[bad] the error has the expected digest" grep -qF "expected: sha256:$DIGEST" "$WORK/bad/out.txt"
fails_before_use denied

run good good "" --annotations "$WORK/refs/vep" -resume
expect "[resumed] the run succeeds" test "$(cat "$WORK/good/exit.txt")" = 0
expect "[resumed] nothing is submitted" test "$(submitted good '[A-Z_]+')" = 0

sed -n '/^Reference checksums/,$p' "$WORK/arrays/out.txt" >&2
rm -rf "$WORK"
log "PASS"
