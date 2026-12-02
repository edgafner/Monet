package com.gafner.monet.gateway

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which repository URL Monet's own plugin takes as its update source (spec "Monet: its own update source"). */
class OwnUpdateRepositoryTest {
  @Test
  fun canonicalWhenNothingConfigured() = assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(emptyList()))

  @Test
  fun configuredCanonicalIsReturned() = assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(listOf(DORKA_UPDATE_REPOSITORY)))

  @Test
  fun mirrorIsReturnedAsConfigured() {
    val mirror = "https://example.test/mirror/plugins/monet/updatePlugins.xml"
    assertEquals(mirror, ownUpdateRepository(listOf("https://other.test/updatePlugins.xml", mirror)))
  }

  @Test
  fun queryAndSlashStillMatch() {
    val q = "https://example.test/plugins/monet/updatePlugins.xml?channel=eap"
    assertEquals(q, ownUpdateRepository(listOf(q)))
    val s = "https://example.test/plugins/monet/updatePlugins.xml/"
    assertEquals(s, ownUpdateRepository(listOf(s)))
  }

  @Test
  fun firstMatchWins() {
    val a = "https://a.test/plugins/monet/updatePlugins.xml"
    val b = "https://b.test/plugins/monet/updatePlugins.xml"
    assertEquals(a, ownUpdateRepository(listOf(a, b)))
  }

  @Test
  fun lookAlikeInQueryIsIgnored() =
    assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(listOf("https://x.test/?next=/plugins/monet/updatePlugins.xml")))

  @Test
  fun unparsableEntryIsSkipped() =
    assertEquals(DORKA_UPDATE_REPOSITORY, ownUpdateRepository(listOf("not a url ::", "https://x.test/other.xml")))
}
