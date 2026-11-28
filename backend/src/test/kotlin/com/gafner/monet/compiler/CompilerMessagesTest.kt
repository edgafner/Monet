package com.gafner.monet.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompilerMessagesTest {
  @Test
  fun parsesPlainErrors() {
    val e = CompilerMessages.parse("/s/A.kt:2:18: error: Type mismatch\n").single()
    assertEquals(CompileError("/s/A.kt", 2, 18, "Type mismatch"), e)
  }

  @Test
  fun ignoresWarnings() {
    assertTrue(CompilerMessages.parse("/s/A.kt:1:1: warning: x\n").isEmpty())
  }
}
