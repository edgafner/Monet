package com.gafner.monet.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CustomizationIdTest {
  @Test
  fun acceptsSimpleIds() {
    assertNotNull(CustomizationId.parse("health-panel"))
    assertNotNull(CustomizationId.parse("a"))
  }

  @Test
  fun refusesBadIds() {
    listOf("", "-a", "a-", "A", "a_b", "a/b", "..", "a".repeat(41)).forEach { assertNull(CustomizationId.parse(it), it) }
  }

  @Test
  fun pluginIdHasNoUserWords() {
    val id = CustomizationId.parse("jira-quick-search")!!
    assertEquals("com.gafner.monet.c." + sha256Hex("jira-quick-search").take(12), id.pluginId)
    assertFalse(id.pluginId.contains("jira"))
    assertEquals("monet-${id.hash12}.jar", id.jarName)
  }
}
