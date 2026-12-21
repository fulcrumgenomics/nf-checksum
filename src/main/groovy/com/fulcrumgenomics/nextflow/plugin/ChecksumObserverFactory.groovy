package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import nextflow.Session
import nextflow.trace.TraceObserverFactoryV2
import nextflow.trace.TraceObserverV2

@CompileStatic
class ChecksumObserverFactory implements TraceObserverFactoryV2 {

    @Override
    Collection<TraceObserverV2> create(Session session) {
        [new ChecksumObserver() as TraceObserverV2]
    }
}
