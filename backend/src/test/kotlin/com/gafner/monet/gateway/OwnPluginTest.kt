package com.gafner.monet.gateway

import com.intellij.openapi.extensions.PluginDescriptor
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertEquals

class OwnPluginTest {
  @AfterTest
  fun tearDown() {
    OwnPlugin.setForTests(null)
  }

  @Test
  fun testNoDescriptorOutsideAPluginClassLoader() {
    assertNull(OwnPlugin.descriptor())
  }

  @Test
  fun testOverrideWins() {
    val fake = Proxy.newProxyInstance(PluginDescriptor::class.java.classLoader, arrayOf(PluginDescriptor::class.java)) { _, method, _ ->
      if (method.name == "getVersion") "9.9" else null
    } as PluginDescriptor
    OwnPlugin.setForTests(fake)
    assertEquals("9.9", OwnPlugin.descriptor()?.version)
  }
}
