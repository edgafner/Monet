package com.gafner.monet.gateway

/**
 * Where [Platform263Gateway.errorsOf] reads a customization's load errors (spec item #9): the error-level records with a throwable
 * that the IDE attributes to it. In the IDE this is the engine's log tap; [NONE] has none (a gateway built without a tap).
 */
fun interface LoadErrorSource {
  /** The load errors attributed to [pluginId] that were logged at or after [sinceMillis], oldest first. */
  fun loadErrorsOf(pluginId: String, sinceMillis: Long): List<AttributedError>

  companion object {
    val NONE: LoadErrorSource = LoadErrorSource { _, _ -> emptyList() }
  }
}
