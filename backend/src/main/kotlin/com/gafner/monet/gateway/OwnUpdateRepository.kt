package com.gafner.monet.gateway

import java.net.URI
import java.net.URISyntaxException

/** Where the dorka server serves Monet's plugin repository; used when the user has not configured one. */
const val DORKA_UPDATE_REPOSITORY: String = "https://dorkag.com/plugins/monet/updatePlugins.xml"

/** The path a configured repository URL ends in when it is Monet's (the same path on a mirror or a proxy). */
const val UPDATE_REPOSITORY_PATH: String = "/plugins/monet/updatePlugins.xml"

/**
 * The repository URL Monet's own plugin takes as its update source: the first of [configuredHosts] (the custom plugin
 * repositories the user configured) whose path, without a trailing `/`, ends in [UPDATE_REPOSITORY_PATH], returned exactly as
 * configured; else [DORKA_UPDATE_REPOSITORY]. Only the path is compared, so a look-alike in the query string does not match, and
 * an entry that does not parse as a URI is skipped.
 */
fun ownUpdateRepository(configuredHosts: List<String>): String =
  configuredHosts.firstOrNull { isOwnRepository(it) } ?: DORKA_UPDATE_REPOSITORY

private fun isOwnRepository(host: String): Boolean {
  val path = try {
    URI(host).rawPath
  }
  catch (_: URISyntaxException) {
    return false
  }
  catch (_: IllegalArgumentException) {
    return false
  }
  return path != null && path.trimEnd('/').endsWith(UPDATE_REPOSITORY_PATH)
}
