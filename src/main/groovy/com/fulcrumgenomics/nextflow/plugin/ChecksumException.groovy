package com.fulcrumgenomics.nextflow.plugin

import groovy.transform.CompileStatic
import groovy.transform.InheritConstructors
import nextflow.exception.AbortRunException

/** Stops the run because a reference is wrong or because the checksum settings are. */
@CompileStatic
@InheritConstructors
class ChecksumException extends AbortRunException {}
