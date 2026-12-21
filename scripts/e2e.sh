#!/usr/bin/env bash
# End-to-end test for nf-checksum on real AWS Batch.
#
# Builds the plugin, creates a throwaway S3 bucket and a Batch queue backed by
# EC2, and runs the test pipeline against references in the bucket. It asserts
# that a good genome and a directory with a checksum file are verified before
# the tasks that need them, by jobs that stream from S3 rather than copy to disk.
# It then asserts that a genome that does not match, and a genome the jobs may
# not read, both fail the run before any task that needs them is submitted, and
# that a resumed run checks nothing again. Every resource is ephemeral and torn
# down on exit, and the test fails if any is left behind.
#
# This creates real AWS resources (one or two m5.xlarge instances for a few
# minutes, two IAM objects, a security group, a launch template, a Batch queue
# and compute environment, and an S3 bucket) and costs well under a dollar.
#
# Requires: aws (v2), jq, java, nextflow, perl. Uses your default AWS
# credentials and region, and the default VPC of that region.
#
# Run:
#   NF_CHECKSUM_E2E=1 bash scripts/e2e.sh
#
# Environment overrides:
#   AWS_REGION          Region to run in (default: your profile's, else us-west-2)
#   NXF_VER             Nextflow version (default: 26.10.0)
#   E2E_INSTANCE_TYPE   Instance type (default: m5.xlarge)
#   E2E_KEEP            If set, skip teardown so you can inspect the resources

set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [[ -z "${NF_CHECKSUM_E2E:-}" ]]; then
  echo "Refusing to run: this launches real AWS resources and costs money." >&2
  echo "Re-run with NF_CHECKSUM_E2E=1 to proceed." >&2
  exit 2
fi

for tool in aws jq java nextflow perl sha256sum; do
  command -v "$tool" >/dev/null 2>&1 || { echo "error: '$tool' not found on PATH" >&2; exit 1; }
done

REGION="${AWS_REGION:-$(aws configure get region 2>/dev/null || echo us-west-2)}"
INSTANCE_TYPE="${E2E_INSTANCE_TYPE:-m5.xlarge}"
IMAGE="public.ecr.aws/docker/library/ubuntu:24.04"
RUN_ID="nf-checksum-e2e-$(date -u +%Y%m%d%H%M%S)-$RANDOM"
LOG_GROUP="/aws/batch/job"
PIPELINE="$REPO/src/test/resources/pipeline/main.nf"
PLUGINS="$REPO/build/e2e-plugins"
TEMP="${TMPDIR:-/tmp}"
WORK="$(mktemp -d "${TEMP%/}/nf-checksum-e2e.XXXXXX")"
export AWS_REGION="$REGION" AWS_DEFAULT_REGION="$REGION" AWS_PAGER=""
export NXF_VER="${NXF_VER:-26.10.0}" NXF_ANSI_LOG=false NXF_AGENT_MODE=false NXF_PLUGINS_DIR="$PLUGINS"

log() { printf '[e2e] %s\n' "$*" >&2; }
die() { printf '[e2e] FAIL: %s\n' "$*" >&2; exit 1; }
pass() { printf '[e2e] ok: %s\n' "$*" >&2; }

# Populated as resources are created; cleanup tears them down in reverse.
BUCKET=""
ROLE=""
PROFILE=""
SECURITY_GROUP=""
LAUNCH_TEMPLATE=""
ENVIRONMENT=""
QUEUE=""
LOG_GROUP_EXISTED="$(aws logs describe-log-groups --log-group-name-prefix "$LOG_GROUP" --query "length(logGroups[?logGroupName=='$LOG_GROUP'])" --output text)"

# Retry a command until it succeeds, because IAM and Batch changes take a while to be visible.
retry() {
  local tries="$1" i
  shift
  for ((i = 1; i < tries; i++)); do
    "$@" 2>/dev/null && return 0
    sleep 10
  done
  "$@"
}

environment_state() {
  aws batch describe-compute-environments --compute-environments "$RUN_ID" --query 'computeEnvironments[0].status' --output text
}

queue_state() {
  aws batch describe-job-queues --job-queues "$RUN_ID" --query 'jobQueues[0].status' --output text
}

# Wait until a state function prints the given status, where None means that the resource is gone.
await() {
  local state="$1" wanted="$2" status i
  for ((i = 0; i < 90; i++)); do
    status="$("$state" 2>/dev/null || echo unknown)"
    [[ "$status" == "$wanted" || ( "$wanted" == None && "$status" == DELETED ) ]] && return 0
    [[ "$status" == INVALID ]] && { log "$state is INVALID"; return 1; }
    sleep 5
  done
  log "$state is $status, not $wanted"
  return 1
}

job_ids() {
  local status
  for status in SUBMITTED PENDING RUNNABLE STARTING RUNNING SUCCEEDED FAILED; do
    aws batch list-jobs --job-queue "$RUN_ID" --job-status "$status" --query 'jobSummaryList[].jobId' --output text | tr '\t' '\n' | grep -v '^None$' || true
  done
}

log_streams() {
  job_ids | grep . | xargs -n 50 aws batch describe-jobs --query 'jobs[].attempts[].container.logStreamName' --output text --jobs 2>/dev/null | tr '\t' '\n' | grep -v '^None$' | sort -u || true
}

# The definitions that Nextflow registered for this run mount the aws CLI from a directory with its ID.
job_definitions() {
  aws batch describe-job-definitions --status ACTIVE --output json |
    jq -r --arg id "$RUN_ID" '.jobDefinitions[] | select(any(.containerProperties.volumes[]?; .host.sourcePath // "" | contains($id))) | .jobDefinitionArn'
}

instances() {
  aws ec2 describe-instances --filters "Name=tag:nf-checksum-e2e,Values=$RUN_ID" "Name=instance-state-name,Values=pending,running,stopping,stopped,shutting-down" --query 'Reservations[].Instances[].InstanceId' --output text
}

# Print each resource of this run that still exists.
leftovers() {
  [[ "$(queue_state)" =~ ^(None|DELETED)$ ]] || echo "job queue $RUN_ID"
  [[ "$(environment_state)" =~ ^(None|DELETED)$ ]] || echo "compute environment $RUN_ID"
  job_definitions | sed 's/^/job definition /'
  instances | tr '\t' '\n' | grep . | sed 's/^/instance /' || true
  aws ec2 describe-security-groups --filters "Name=group-name,Values=$RUN_ID" --query 'SecurityGroups[].GroupId' --output text | grep . | sed 's/^/security group /' || true
  aws ec2 describe-launch-templates --filters "Name=launch-template-name,Values=$RUN_ID" --query 'LaunchTemplates[].LaunchTemplateId' --output text | grep . | sed 's/^/launch template /' || true
  aws iam get-role --role-name "$RUN_ID" >/dev/null 2>&1 && echo "role $RUN_ID"
  aws iam get-instance-profile --instance-profile-name "$RUN_ID" >/dev/null 2>&1 && echo "instance profile $RUN_ID"
  aws s3api head-bucket --bucket "$RUN_ID" >/dev/null 2>&1 && echo "bucket $RUN_ID"
  return 0
}

cleanup() {
  local code=$? streams stream definition remaining
  trap - EXIT
  set +e
  if [[ -n "${E2E_KEEP:-}" ]]; then
    log "E2E_KEEP set; leaving every resource called $RUN_ID up, and the logs in $WORK"
    exit "$code"
  fi
  log "tearing down"
  if [[ -n "$QUEUE" ]]; then
    streams="$(log_streams)"
    aws batch update-job-queue --job-queue "$RUN_ID" --state DISABLED >/dev/null
    await queue_state VALID
    retry 12 aws batch delete-job-queue --job-queue "$RUN_ID" >/dev/null
    await queue_state None
  fi
  if [[ -n "$ENVIRONMENT" && "$(environment_state)" != None ]]; then
    aws batch update-compute-environment --compute-environment "$RUN_ID" --state DISABLED >/dev/null
    await environment_state VALID
    retry 12 aws batch delete-compute-environment --compute-environment "$RUN_ID" >/dev/null
    await environment_state None
  fi
  for definition in $(job_definitions); do
    aws batch deregister-job-definition --job-definition "$definition"
  done
  for stream in ${streams:-}; do
    aws logs delete-log-stream --log-group-name "$LOG_GROUP" --log-stream-name "$stream" 2>/dev/null
  done
  if [[ "$LOG_GROUP_EXISTED" == 0 && "$(aws logs describe-log-streams --log-group-name "$LOG_GROUP" --max-items 1 --query 'length(logStreams)' --output text 2>/dev/null | head -1)" == 0 ]]; then
    aws logs delete-log-group --log-group-name "$LOG_GROUP"
  fi
  [[ -n "$LAUNCH_TEMPLATE" ]] && aws ec2 delete-launch-template --launch-template-id "$LAUNCH_TEMPLATE" >/dev/null
  [[ -n "$SECURITY_GROUP" ]] && retry 30 aws ec2 delete-security-group --group-id "$SECURITY_GROUP" >/dev/null
  if [[ -n "$PROFILE" ]]; then
    aws iam remove-role-from-instance-profile --instance-profile-name "$PROFILE" --role-name "$ROLE" 2>/dev/null
    aws iam delete-instance-profile --instance-profile-name "$PROFILE"
  fi
  if [[ -n "$ROLE" ]]; then
    aws iam detach-role-policy --role-name "$ROLE" --policy-arn arn:aws:iam::aws:policy/service-role/AmazonEC2ContainerServiceforEC2Role 2>/dev/null
    aws iam delete-role-policy --role-name "$ROLE" --policy-name bucket 2>/dev/null
    aws iam delete-role --role-name "$ROLE"
  fi
  [[ -n "$BUCKET" ]] && aws s3 rb "s3://$BUCKET" --force >/dev/null
  remaining="$(leftovers)"
  if [[ -n "$remaining" ]]; then
    log "FAIL: left behind:"
    printf '%s\n' "$remaining" >&2
    code=1
  else
    pass "nothing is left behind in AWS"
  fi
  if [[ "$code" == 0 ]]; then
    rm -rf "$WORK"
    log "PASS"
  else
    log "the logs of the failed test are in $WORK"
  fi
  exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

log "building the plugin"
(cd "$REPO" && ./gradlew --quiet stagePlugin)
VERSION="$(sed -n "s/^version = '\(.*\)'/\1/p" "$REPO/build.gradle")"
mkdir -p "$PLUGINS"
rm -rf "$PLUGINS/nf-checksum-$VERSION"
cp -R "$REPO/build/test-plugins/nf-checksum-$VERSION" "$PLUGINS/"

log "creating $RUN_ID in $REGION"
if [[ "$REGION" == us-east-1 ]]; then
  aws s3api create-bucket --bucket "$RUN_ID" >/dev/null
else
  aws s3api create-bucket --bucket "$RUN_ID" --create-bucket-configuration "LocationConstraint=$REGION" >/dev/null
fi
BUCKET="$RUN_ID"

mkdir -p "$WORK/refs/good" "$WORK/refs/bad" "$WORK/refs/denied" "$WORK/refs/vep/116"
head -c 24000000 /dev/urandom >"$WORK/refs/good/genome.fa"
cp "$WORK/refs/good/genome.fa" "$WORK/refs/bad/genome.fa"
printf 'x' >>"$WORK/refs/bad/genome.fa"
cp "$WORK/refs/good/genome.fa" "$WORK/refs/denied/genome.fa"
for name in info.txt "with space.txt" "it's quoted.txt" synonyms.tsv; do
  printf '%s\n' "$name" >"$WORK/refs/vep/116/$name"
done
(cd "$WORK/refs/vep" && find 116 -type f -exec sha256sum {} + >"$WORK/SHA256SUMS")
DIGEST="$(sha256sum <"$WORK/refs/good/genome.fa" | cut -d' ' -f1)"
aws s3 cp --recursive --only-show-errors "$WORK/refs" "s3://$BUCKET/refs"

aws iam create-role --role-name "$RUN_ID" --tags "Key=nf-checksum-e2e,Value=$RUN_ID" --assume-role-policy-document \
  '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}' >/dev/null
ROLE="$RUN_ID"
aws iam attach-role-policy --role-name "$ROLE" --policy-arn arn:aws:iam::aws:policy/service-role/AmazonEC2ContainerServiceforEC2Role
aws iam put-role-policy --role-name "$ROLE" --policy-name bucket --policy-document "$(jq -n --arg bucket "arn:aws:s3:::$BUCKET" '{
  Version: "2012-10-17",
  Statement: [
    {Effect: "Allow", Action: "s3:*", Resource: [$bucket, ($bucket + "/*")]},
    {Effect: "Deny", Action: "s3:GetObject", Resource: ($bucket + "/refs/denied/*")}
  ]
}')"
aws iam create-instance-profile --instance-profile-name "$RUN_ID" >/dev/null
PROFILE="$RUN_ID"
aws iam add-role-to-instance-profile --instance-profile-name "$PROFILE" --role-name "$ROLE"
aws iam wait instance-profile-exists --instance-profile-name "$PROFILE"
PROFILE_ARN="$(aws iam get-instance-profile --instance-profile-name "$PROFILE" --query InstanceProfile.Arn --output text)"

VPC="$(aws ec2 describe-vpcs --filters Name=is-default,Values=true --query 'Vpcs[0].VpcId' --output text)"
[[ "$VPC" == vpc-* ]] || die "no default VPC in $REGION"
SUBNETS="$(aws ec2 describe-subnets --filters "Name=vpc-id,Values=$VPC" Name=map-public-ip-on-launch,Values=true --query 'Subnets[].SubnetId' --output json)"
SECURITY_GROUP="$(aws ec2 create-security-group --group-name "$RUN_ID" --description "nf-checksum e2e ($RUN_ID)" --vpc-id "$VPC" --query GroupId --output text)"

USER_DATA="$(base64 <<EOF | tr -d '\n'
MIME-Version: 1.0
Content-Type: multipart/mixed; boundary="==E2E=="

--==E2E==
Content-Type: text/x-shellscript; charset="us-ascii"

#!/bin/bash
set -euxo pipefail
dnf install -y unzip
curl -fsSL --retry 5 https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip -o /tmp/awscli.zip
unzip -q /tmp/awscli.zip -d /tmp
/tmp/aws/install -i /opt/$RUN_ID -b /opt/$RUN_ID/bin

--==E2E==--
EOF
)"
LAUNCH_TEMPLATE="$(aws ec2 create-launch-template --launch-template-name "$RUN_ID" --query LaunchTemplate.LaunchTemplateId --output text --launch-template-data "$(jq -n --arg data "$USER_DATA" '{
  UserData: $data,
  MetadataOptions: {HttpTokens: "required", HttpPutResponseHopLimit: 2}
}')")"

create_environment() {
  aws batch create-compute-environment --compute-environment-name "$RUN_ID" --type MANAGED --state ENABLED --compute-resources "$(jq -n \
    --arg id "$RUN_ID" --arg type "$INSTANCE_TYPE" --arg role "$PROFILE_ARN" --arg group "$SECURITY_GROUP" --arg template "$LAUNCH_TEMPLATE" --argjson subnets "$SUBNETS" '{
      type: "EC2",
      allocationStrategy: "BEST_FIT_PROGRESSIVE",
      minvCpus: 0,
      maxvCpus: 8,
      instanceTypes: [$type],
      ec2Configuration: [{imageType: "ECS_AL2023"}],
      subnets: $subnets,
      securityGroupIds: [$group],
      instanceRole: $role,
      launchTemplate: {launchTemplateId: $template, version: "$Latest"},
      tags: {"nf-checksum-e2e": $id, Name: $id}
    }')" >/dev/null
}
ENVIRONMENT="$RUN_ID"
retry 6 create_environment
await environment_state VALID || die "the compute environment is not valid"
aws batch create-job-queue --job-queue-name "$RUN_ID" --priority 1 --state ENABLED --compute-environment-order "order=1,computeEnvironment=$RUN_ID" >/dev/null
QUEUE="$RUN_ID"
await queue_state VALID || die "the job queue is not valid"

# Nextflow reads the exported keys only when no profile is set.
CREDENTIALS="$(aws configure export-credentials --format env)"
eval "$CREDENTIALS"
unset AWS_PROFILE AWS_DEFAULT_PROFILE

# Run the test pipeline in a directory of its own with the genome under refs/<genome>, and record its exit code.
run() {
  local name="$1" genome="$2"
  shift 2
  mkdir -p "$WORK/$name"
  cat >"$WORK/$name/nextflow.config" <<EOF
plugins {
    id 'nf-checksum@$VERSION'
    id 'nf-amazon'
}
workDir = 's3://$BUCKET/work/$name'
aws {
    region = '$REGION'
    batch { cliPath = '/opt/$RUN_ID/bin/aws' }
}
process {
    executor = 'awsbatch'
    queue = '$RUN_ID'
    container = '$IMAGE'
    cpus = 1
    memory = '500 MB'
    publishDir = [enabled: false]
    withName: 'ALIGN|CALL' { publishDir = [enabled: false] }
    withName: 'NF_CHECKSUM' { cpus = 2 }
}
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
    perl -e 'alarm shift; exec @ARGV' 1500 nextflow run "$PIPELINE" --genome "s3://$BUCKET/refs/$genome/genome.fa" "$@" >>out.txt 2>&1 || code=$?
    echo "$code" >exit.txt
  )
  log "run '$name' exited with $(cat "$WORK/$name/exit.txt")"
}

submitted() {
  grep -cE "Submitted process > $2( |\$)" "$WORK/$1/.nextflow.log" || true
}

# Print the line of the log where a task was first submitted or completed.
line_of() {
  { grep -nE "$2" "$WORK/$1/.nextflow.log" || true; } | head -1 | cut -d: -f1
}

expect() {
  local description="$1"
  shift
  "$@" || die "$description"
  pass "$description"
}

fails_before_use() {
  local name="$1"
  expect "[$name] the run fails" test "$(cat "$WORK/$name/exit.txt")" != 0
  expect "[$name] tasks that need no reference still run" test "$(submitted "$name" TRIM)" = 2
  expect "[$name] no task that needs the genome is submitted" test "$(submitted "$name" ALIGN)" = 0
}

log "running with good references; the first instance takes a few minutes to start"
run good good --annotations "s3://$BUCKET/refs/vep"
expect "[good] the run succeeds" test "$(cat "$WORK/good/exit.txt")" = 0
expect "[good] each reference is checked by one job" test "$(submitted good NF_CHECKSUM)" = 2
expect "[good] all five files are verified" test "$(cut -f6 "$WORK/good/checksums.tsv" | grep -c '^verified$')" = 5
expect "[good] the genome is verified before it is used" test \
  "$(line_of good 'Task completed.*name: NF_CHECKSUM \(genome\.fa\)')" -lt "$(line_of good 'Submitted process > ALIGN')"
CHECK_DIR="$(sed -n 's/.*name: NF_CHECKSUM (genome\.fa);.* workDir: \([^] ]*\).*/\1/p' "$WORK/good/.nextflow.log" | head -1 | sed 's,^\(s3:\)*/*,,')"
[[ "$CHECK_DIR" == "$BUCKET"/* ]] || die "no work directory in the log for the check"
CHECK_DIR="s3://$CHECK_DIR"
aws s3 cp --only-show-errors "$CHECK_DIR/.command.sh" "$WORK/check.sh"
aws s3 cp --only-show-errors "$CHECK_DIR/.command.run" "$WORK/check.run"
expect "[good] the check streams from S3" grep -qF "s3 cp --only-show-errors" "$WORK/check.sh"
expect "[good] the check copies no reference to disk" test "$(grep -cF 'refs/good/genome.fa' "$WORK/check.run")" = 0

log "running with a resumed run, a mismatch and an unreadable genome at once"
cp "$WORK/good/out.txt" "$WORK/first.txt"
: >"$WORK/good/out.txt"
run good good --annotations "s3://$BUCKET/refs/vep" -resume &
run bad bad &
run denied denied &
wait

expect "[resumed] the run succeeds" test "$(cat "$WORK/good/exit.txt")" = 0
expect "[resumed] nothing is submitted" test "$(submitted good '[A-Z_]+')" = 0
expect "[resumed] the summary says so" grep -q 'only used by cached tasks' "$WORK/good/out.txt"
fails_before_use bad
expect "[bad] the error has the expected digest" grep -qF "expected: sha256:$DIGEST" "$WORK/bad/out.txt"
expect "[bad] the error has the computed digest" grep -qF "computed: sha256:$(sha256sum <"$WORK/refs/bad/genome.fa" | cut -d' ' -f1)" "$WORK/bad/out.txt"
fails_before_use denied
expect "[denied] the genome is reported as not checked" grep -q 'could not be checked' "$WORK/denied/out.txt"
