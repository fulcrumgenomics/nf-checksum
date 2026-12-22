process NF_CHECKSUM {
    tag "${label}"

    cache false
    errorStrategy 'retry'
    maxRetries 1
    maxForks 4

    input:
    tuple val(id), val(label), val(tool), val(download), val(sources), path(files, stageAs: 'reference?')

    output:
    path 'digests.tsv'

    script:
    def stream = download ? "${download} \"\${sources[i]}\" - |" : ''
    def redirect = download ? '' : '< "reference$(( i + 1 ))"'
    """
    set -euo pipefail

    sources=(${sources.join(' ')})

    compute() {
        local i digest
        for (( i = \$1; i < \${#sources[@]}; i += ${task.cpus} )); do
            digest=\$(${stream} ${tool} ${redirect}) || digest=\$(sleep 5; ${stream} ${tool} ${redirect}) || {
                echo "nf-checksum: could not compute the ${tool} of \${sources[i]}" >&2
                continue
            }
            printf '%s\\t%s\\n' "\$i" "\${digest%% *}"
        done
    }

    compute_all() {
        local worker workers=()
        for (( worker = 0; worker < ${task.cpus}; worker++ )); do
            compute "\$worker" > "worker.\$worker" &
            workers+=("\$!")
        done
        for worker in "\${workers[@]}"; do
            wait "\$worker"
        done
    }

    TIMEFORMAT=%R
    { time compute_all 2>&3; } 3>&2 2> seconds

    cat worker.* > computed.tsv
    [ -s computed.tsv ] || exit 1

    {
        cat computed.tsv
        printf 'seconds\\t%s\\n' "\$(tail -n 1 seconds)"
        printf 'finished\\t%s\\n' "\$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    } > digests.tsv
    """
}
