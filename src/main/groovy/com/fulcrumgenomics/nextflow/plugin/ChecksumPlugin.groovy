package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import nextflow.plugin.BasePlugin
import org.pf4j.PluginWrapper

/** The nf-checksum Nextflow plugin entrypoint. */
@CompileStatic
class ChecksumPlugin extends BasePlugin {

    ChecksumPlugin(PluginWrapper wrapper) {
        super(wrapper)
    }
}
