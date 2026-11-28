package com.gafner.monet.testing

import com.intellij.diagnostic.hprof.action.SystemTempFilenameSupplier
import com.intellij.diagnostic.hprof.analysis.AnalyzeClassloaderReferencesGraph
import com.intellij.diagnostic.hprof.analysis.HProfAnalysis
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.util.MemoryDumpHelper
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The IDE's own class loader reference analysis (the one `DynamicPlugins` uses) of a fresh heap dump written to [hprof]: the paths
 * from the GC roots to the class loader of [pluginId]. For a failure message when a loader that should be collected is not.
 */
fun leakReport(pluginId: String, hprof: Path): String {
  MemoryDumpHelper.captureMemoryDump(hprof.toString())
  return FileChannel.open(hprof, StandardOpenOption.READ).use { channel ->
    val analysis = HProfAnalysis(channel, SystemTempFilenameSupplier()) { context, lists, indicator ->
      AnalyzeClassloaderReferencesGraph(context, lists, pluginId).analyze(indicator).mainReport.toString()
    }
    analysis.onlyStrongReferences = true
    analysis.includeClassesAsRoots = false
    analysis.setIncludeMetaInfo(false)
    analysis.analyze(EmptyProgressIndicator())
  }
}
