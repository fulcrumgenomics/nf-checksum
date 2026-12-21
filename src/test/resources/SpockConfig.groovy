runner {
    parallel {
        enabled true
        defaultSpecificationExecutionMode 'SAME_THREAD'
        defaultExecutionMode 'SAME_THREAD'
        fixed(Math.max(2, Math.min(5, Runtime.runtime.availableProcessors().intdiv(2))))
    }
}
