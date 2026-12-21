process NF_CHECKSUM {
    tag "${label}"

    cache false
    errorStrategy 'retry'
    maxRetries 1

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
            digest=\$(${stream} ${tool} ${redirect}) || {
                echo "nf-checksum: could not compute the ${tool} of \${sources[i]}" >&2
                exit 1
            }
            printf '%s\\t%s\\n' "\$i" "\${digest%% *}"
        done
    }

    workers=()
    for (( worker = 0; worker < ${task.cpus}; worker++ )); do
        compute "\$worker" > "worker.\$worker" &
        workers+=("\$!")
    done
    for worker in "\${workers[@]}"; do
        wait "\$worker"
    done

    cat worker.* > digests.tsv
    """
}
