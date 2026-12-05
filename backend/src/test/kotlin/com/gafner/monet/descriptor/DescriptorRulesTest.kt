package com.gafner.monet.descriptor

import com.gafner.monet.descriptor.DescriptorResult.Invalid
import com.gafner.monet.descriptor.DescriptorResult.Ok
import com.gafner.monet.store.CustomizationId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DescriptorRulesTest {
  private val id = CustomizationId.parse("health-panel")!!
  private val ctx = DescriptorContext(
    id = id,
    version = 7,
    ideBranch = "263",
    availablePlugins = setOf("com.intellij.modules.platform", "com.intellij.modules.lang"),
    availableModules = COMPOSE_MODULES.toSet(),
    composeEnabled = true,
  )

  private val base = """<idea-plugin><name>Health Panel</name><description>Shows health.</description><dependencies><plugin id="com.intellij.modules.platform"/></dependencies></idea-plugin>"""
  private val noDeps = """<idea-plugin><name>Health Panel</name></idea-plugin>"""
  private val composeBase = base.replace(
    "</dependencies>",
    COMPOSE_MODULES.joinToString("") { """<module name="$it"/>""" } + "</dependencies>",
  )
  private val withListenerAndPostStartup = withChild(
    """<applicationListeners><listener class="a.L" topic="a.T"/></applicationListeners>""" +
      """<extensions defaultExtensionNs="com.intellij"><postStartupActivity implementation="a.P"/><toolWindow id="Health" factoryClass="a.F"/></extensions>""",
  )

  private fun apply(xml: String, c: DescriptorContext = ctx) = DescriptorRules.apply(xml, c)
  private fun withChild(child: String) = base.replace("</idea-plugin>", "$child</idea-plugin>")
  private fun withRootAttr(attr: String) = base.replace("<idea-plugin>", "<idea-plugin $attr>")
  private fun withExtension(ext: String) = withChild("""<extensions defaultExtensionNs="com.intellij">$ext</extensions>""")
  private fun depOn(pluginId: String) = base.replace("</dependencies>", """<plugin id="$pluginId"/></dependencies>""")

  @Test
  fun baseIsOk() {
    assertIs<Ok>(apply(base))
  }

  @Test
  fun setsEngineFields() {
    val ok = apply(base) as Ok
    assertContains(ok.xml, "<id>com.gafner.monet.c.${id.hash12}</id>")
    assertContains(ok.xml, "<version>7</version>")
    assertContains(ok.xml, """since-build="263"""")
    assertContains(ok.xml, """until-build="263.*"""")
    assertContains(ok.xml, """strict-until-build="263.*"""")
    assertContains(ok.xml, "<name>Customization: Health Panel</name>")
    assertContains(ok.xml, "<vendor>Monet</vendor>")
    assertEquals("Health Panel", ok.name)
  }

  @Test
  fun addsPlatformDependencyWhenMissing() {
    val ok = apply(noDeps) as Ok
    assertContains(ok.xml, """<plugin id="com.intellij.modules.platform"/>""")
    assertEquals(listOf("com.intellij.modules.platform"), ok.declaredPlugins)
  }

  @Test
  fun overridesClaudesIdAndVersion() {
    val ok = apply(base.replace("<name>", "<id>com.gafner.monet</id><version>99</version><name>")) as Ok
    assertFalse(ok.xml.contains("com.gafner.monet<"))
    assertFalse(ok.xml.contains("<version>99"))
    listOf("<id>", "<name>", "<version>", "<vendor>", "<idea-version ").forEach { tag ->
      assertEquals(1, Regex(Regex.escape(tag)).findAll(ok.xml).count(), "$tag in ${ok.xml}")
    }
  }

  private fun problemsOf(xml: String) = (apply(xml) as Invalid).problems

  @Test
  fun refusesExtensionPointNamedByPointAttribute() {
    val p = problemsOf(withExtension("""<extension point="com.intellij.httpRequestHandler" implementation="a.B"/>""""))
    assertTrue(p.any { it.startsWith("refused: ") && it.contains("point=") }, "$p")
  }

  @Test
  fun refusesNamespacedExtensionElements() {
    val bare = problemsOf(withChild("""<extensions><httpRequestHandler xmlns="com.intellij" implementation="a.B"/></extensions>""""))
    assertTrue(bare.any { it.contains("XML namespaces are not allowed") }, "$bare")
    val prefixed = problemsOf(withChild("""<extensions><i:jbProtocolCommand xmlns:i="com.intellij" implementation="a.B"/></extensions>""""))
    assertTrue(prefixed.any { it.contains("XML namespaces are not allowed") }, "$prefixed")
  }

  @Test
  fun refusesExtensionsWithoutDefaultNamespace() {
    val p = problemsOf(withChild("""<extensions><httpRequestHandler implementation="a.B"/></extensions>""""))
    assertTrue(p.any { it.contains("defaultExtensionNs") }, "$p")
    val legacy = problemsOf(withChild("""<extensions xmlns="com.intellij"><postStartupActivity implementation="a.P"/></extensions>""""))
    assertTrue(legacy.any { it.contains("defaultExtensionNs") }, "$legacy")
  }

  @Test
  fun refusesPrefixedAttributes() {
    val p = problemsOf(withExtension("""<applicationService xmlns:x="u" serviceImplementation="a.B" x:overrides="true"/>""""))
    assertTrue(p.any { it.contains("XML namespaces are not allowed") && it.contains("x:overrides") }, "$p")
  }

  @Test
  fun refusesProhibitAndUnknownActionContent() {
    val prohibit = problemsOf(withChild("""<actions><prohibit id="EditorCopy"/></actions>""""))
    assertTrue(prohibit.any { it.startsWith("refused: ") && it.contains("<prohibit> is not allowed in <actions>") }, "$prohibit")
    val foo = problemsOf(withChild("""<actions><action id="x.say" class="a.Say"><foo/></action></actions>""""))
    assertTrue(foo.any { it.contains("<foo> is not allowed in <actions>") }, "$foo")
    assertIs<Ok>(apply(withChild("""<actions><group id="x.g"><action id="x.say" class="a.Say"><add-to-group group-id="x.g"/><keyboard-shortcut keymap="K" first-keystroke="ctrl A"/></action><separator/><reference ref="x.say"/></group></actions>"""")))
  }

  /** Final review (ledger l.138): what a top-level `<reference>`, a `<separator>` and an action may hold. */
  @Test
  fun referenceSeparatorAndGestureRules() {
    // A top-level <reference> may put an existing action into a group: the IDE takes it out again on unload.
    assertIs<Ok>(apply(withChild("""<actions><reference ref="EditorCopy"><add-to-group group-id="ToolsMenu" anchor="last"/></reference></actions>""")))
    // ... but nothing else.
    val synonym = problemsOf(withChild("""<actions><reference ref="EditorCopy"><synonym text="dup"/></reference></actions>"""))
    assertTrue(synonym.any { it.contains("<synonym> is not allowed in <actions>") }, "$synonym")
    // A <reference> inside a group adds the action there already: it holds nothing.
    val nested = problemsOf(withChild("""<actions><group id="x.g"><reference ref="EditorCopy"><add-to-group group-id="ToolsMenu"/></reference></group></actions>"""))
    assertTrue(nested.any { it.contains("<add-to-group> is not allowed in <actions>") }, "$nested")
    // A separator added to another group stays there for good after the unload: refused, at the top and inside a group.
    for (xml in listOf(
      """<actions><separator><add-to-group group-id="ToolsMenu"/></separator></actions>""",
      """<actions><group id="x.g2"><separator><add-to-group group-id="ToolsMenu"/></separator></group></actions>""",
    )) {
      val sep = problemsOf(withChild(xml))
      assertTrue(sep.any { it.contains("<add-to-group> inside <separator> is not allowed") }, "$sep")
    }
    // An action may have a keyboard gesture.
    assertIs<Ok>(apply(withChild("""<actions><action id="x.g" class="a.G"><keyboard-gesture-shortcut key="ctrl" modifier="dblClick" keymap="${'$'}default"/></action></actions>""")))
  }

  @Test
  fun refusesOverridesOfAnyValue() {
    listOf("1", "false", " true ", "true").forEach { v ->
      val p = problemsOf(withExtension("""<applicationService serviceImplementation="a.B" overrides="$v"/>""""))
      assertTrue(p.any { it.startsWith("refused: overrides is not allowed") }, "$v -> $p")
    }
  }

  @Test
  fun readsImplementationClassAlias() {
    val ok = apply(withExtension("""<postStartupActivity implementationClass="a.P"/>"""")) as Ok
    assertEquals("a.P", ok.extensions.single().implementation)
  }

  @Test
  fun refusesNamespacedRoot() {
    val p = problemsOf(base.replace("<idea-plugin>", """<idea-plugin xmlns="http://example.com/ns">""""))
    assertTrue(p.any { it.contains("XML namespaces are not allowed") }, "$p")
  }

  @Test
  fun refusesUnregisterAndIdlessActions() {
    val unreg = problemsOf(withChild("""<actions><unregister id="EditorCopy"/></actions>""""))
    assertTrue(unreg.any { it.startsWith("refused: ") && it.contains("<unregister>") }, "$unreg")
    val idless = problemsOf(withChild("""<actions><action class="a.Say" text="Say"/></actions>""""))
    assertTrue(idless.any { it.startsWith("refused: ") && it.contains("action without id") }, "$idless")
  }

  @Test
  fun refusesUnknownTopLevelElementAndBlankName() {
    val p = problemsOf(withChild("<change-notes>x</change-notes>"))
    assertTrue(p.any { it.startsWith("refused: ") && it.contains("change-notes") }, "$p")
    val blank = problemsOf(base.replace("Health Panel", " Customization:  "))
    assertTrue(blank.any { it.contains("<name>") }, "$blank")
  }

  @Test
  fun refusesEachForbiddenConstruct() = mapOf(
    withChild("""<xi:include xmlns:xi="http://www.w3.org/2001/XInclude" href="x.xml"/>""") to "xi:include",
    withChild("""<depends optional="true" config-file="x.xml">com.intellij.modules.lang</depends>""") to "config-file",
    withChild("""<content><module name="x"/></content>""") to "content",
    withChild("""<module value="com.example.alias"/>""") to "module value",
    withRootAttr("""package="a.b"""") to "package",
    withChild("""<incompatible-with>com.example</incompatible-with>""") to "incompatible-with",
    withChild("""<product-descriptor code="X" release-date="20260101" release-version="1"/>""") to "product-descriptor",
    withRootAttr("""require-restart="true"""") to "require-restart",
    withRootAttr("""implementation-detail="true"""") to "implementation-detail",
    withRootAttr("""use-idea-classloader="true"""") to "use-idea-classloader",
    withRootAttr("""foo="x"""") to "foo",
    withChild("""<application-components><component><implementation-class>a.B</implementation-class></component></application-components>""") to "application-components",
    withChild("""<project-components><component><implementation-class>a.B</implementation-class></component></project-components>""") to "project-components",
    withChild("""<actions><group text="x"/></actions>""") to "group without id",
    withExtension("""<applicationService serviceImplementation="a.B" overrides="true"/>""") to "overrides",
    withExtension("""<httpRequestHandler implementation="a.B"/>""") to "httpRequestHandler",
    withExtension("""<jbProtocolCommand implementation="a.B"/>""") to "jbProtocolCommand",
    withExtension("""<appStarter implementation="a.B"/>""") to "appStarter",
  ).forEach { (xml, named) ->
    val p = (apply(xml) as Invalid).problems
    assertTrue(p.any { it.startsWith("refused: ") && it.contains(named) }, "$named -> $p")
  }

  @Test
  fun refusesDoctypeAndEntities() {
    val p = (apply("""<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><idea-plugin><name>&e;</name></idea-plugin>""") as Invalid).problems
    assertTrue(p.single().startsWith("refused: DOCTYPE"), "$p")
  }

  @Test
  fun refusesDependencyOnAnotherCustomization() {
    val p = (apply(depOn("com.gafner.monet.c.abcdef123456")) as Invalid).problems
    assertTrue(p.single().startsWith("refused: dependency on another customization"), "$p")
  }

  @Test
  fun refusesDependencyOnMonetItself() {
    // Refused even when the IDE has it (it always does): our own id is not a customization, but a customization may not need it.
    val p = (apply(depOn("com.gafner.monet"), ctx.copy(availablePlugins = ctx.availablePlugins + "com.gafner.monet")) as Invalid).problems
    assertEquals(listOf("refused: a customization cannot depend on Monet itself"), p)
  }

  @Test
  fun missingDependencyRefusedByName() {
    val r = apply(depOn("org.jetbrains.kotlin"), ctx.copy(availablePlugins = setOf("com.intellij.modules.platform"))) as Invalid
    assertTrue(r.problems.single().contains("org.jetbrains.kotlin"))
  }

  @Test
  fun composeDisabledRefused() {
    assertContains((apply(composeBase, ctx.copy(composeEnabled = false)) as Invalid).problems.single(), "Compose UI plugin is disabled")
    assertIs<Ok>(apply(composeBase))
  }

  @Test
  fun marksRunsOnItsOwn() {
    val ok = apply(withListenerAndPostStartup) as Ok
    assertEquals(listOf("a.L"), ok.listeners)
    assertTrue(ok.extensions.single { it.qualifiedName == "com.intellij.postStartupActivity" }.runsOnItsOwn)
    assertFalse(ok.extensions.single { it.qualifiedName == "com.intellij.toolWindow" }.runsOnItsOwn)
    assertEquals(listOf("Health"), ok.toolWindowIds)
  }

  @Test
  fun collectsToolWindowAndActionIds() {
    val ok = apply(
      withExtension("""<toolWindow id="Health" factoryClass="a.F"/>""").replace(
        "</idea-plugin>",
        """<actions><action id="x.say" class="a.Say" text="Say"/></actions></idea-plugin>""",
      ),
    ) as Ok
    assertEquals(listOf("Health"), ok.toolWindowIds)
    assertEquals(listOf("x.say"), ok.actionIds)
  }

  @Test
  fun nameOfReadsTheFirstNameOnly() {
    assertEquals("Health Panel", DescriptorRules.nameOf(base))
    assertEquals("A & B", DescriptorRules.nameOf("<idea-plugin><name>  A &amp; B </name><name>C</name></idea-plugin>"))
    assertEquals(null, DescriptorRules.nameOf("<idea-plugin><name> </name></idea-plugin>"))
    assertEquals(null, DescriptorRules.nameOf("<other><name>X</name></other>"))
    assertEquals(null, DescriptorRules.nameOf("<idea-plugin><name>X</name>"))
    assertEquals(null, DescriptorRules.nameOf("""<!DOCTYPE idea-plugin [<!ENTITY x "X">]><idea-plugin><name>&x;</name></idea-plugin>"""))
  }

  // ---- icons ----

  private val seen = mutableListOf<Triple<String, List<String>, List<String>>>()
  private val iconCtx = ctx.copy(iconExists = { ref, p, m -> seen += Triple(ref, p, m); ref == "AllIcons.Nodes.Plugin" })

  private fun refusal(ref: String, element: String) =
    """refused: icon "$ref" on $element is not an icon of this IDE; use an AllIcons reference from https://intellij-icons.jetbrains.design/"""

  private fun pathRefusal(ref: String, element: String) =
    """refused: icon "$ref" on $element names no file of this customization's resources/ folder (resources/icons/x.svg is """ +
      """written icon="/icons/x.svg"); or use an AllIcons reference from https://intellij-icons.jetbrains.design/"""

  @Test
  fun pathIconIsRefusedNamingTheResourcesFolder() {
    val r = apply(withExtension("""<toolWindow id="H" factoryClass="a.F" icon="/icons/none.svg"/>"""), iconCtx) as Invalid
    assertEquals(listOf(pathRefusal("/icons/none.svg", "<toolWindow> H")), r.problems)
  }

  /** The IDE reads `icons/MyIcons.png` as a class field (it contains "Icons."), so Claude is told how a file is written. */
  @Test
  fun reflectiveReferenceWithASlashIsToldAboutTheLeadingSlash() {
    val r = apply(withExtension("""<toolWindow id="H" factoryClass="a.F" icon="icons/MyIcons.png"/>"""), iconCtx) as Invalid
    assertEquals(
      listOf(refusal("icons/MyIcons.png", "<toolWindow> H") + """; the IDE reads it as an icon class field: a file of your own is written with a leading / (icon="/icons/x.svg")"""),
      r.problems,
    )
  }

  @Test
  fun knownIconPasses() {
    assertIs<Ok>(apply(withExtension("""<toolWindow id="Health" factoryClass="a.F" icon="AllIcons.Nodes.Plugin"/>"""), iconCtx))
  }

  @Test
  fun unknownToolWindowIconIsRefused() {
    val r = apply(withExtension("""<toolWindow id="Health" factoryClass="a.F" icon="AllIcons.Nope.Nope"/>"""), iconCtx) as Invalid
    assertEquals(listOf(refusal("AllIcons.Nope.Nope", "<toolWindow> Health")), r.problems)
  }

  @Test
  fun actionGroupAndNestedActionIconsAreChecked() {
    val xml = withChild(
      """<actions><group id="g" icon="AllIcons.X.G"><action id="a" class="a.A" icon="AllIcons.X.A"/></group>""" +
        """<action id="b" class="a.B" icon="AllIcons.Nodes.Plugin"/></actions>""",
    )
    val r = apply(xml, iconCtx) as Invalid
    assertEquals(listOf(refusal("AllIcons.X.G", "<group> g"), refusal("AllIcons.X.A", "<action> a")), r.problems)
  }

  @Test
  fun elementWithoutIdIsNamedByTag() {
    val r = apply(withExtension("""<typeIcon className="a.T" icon="AllIcons.X.T"/>"""), iconCtx) as Invalid
    assertEquals(listOf(refusal("AllIcons.X.T", "<typeIcon>")), r.problems)
  }

  /**
   * Spec "The check on Apply": the `icon` attribute of any extension element is checked, not only a tool window's, so an icon
   * Claude puts on a settings page or a file type is held to the same rule.
   */
  @Test
  fun iconOfAnyExtensionIsChecked() {
    val r = apply(withExtension("""<applicationConfigurable id="c" instance="a.C" displayName="C" icon="AllIcons.X.C"/>"""), iconCtx) as Invalid
    assertEquals(listOf(refusal("AllIcons.X.C", "<applicationConfigurable> c")), r.problems)
  }

  @Test
  fun blankIconIsNotChecked() {
    assertIs<Ok>(apply(withExtension("""<toolWindow id="Health" factoryClass="a.F" icon=" "/>"""), iconCtx))
    assertTrue(seen.isEmpty())
  }

  @Test
  fun iconProblemsComeAfterTheOthers() {
    val xml = withChild("""<extensions defaultExtensionNs="com.intellij"><toolWindow id="H" factoryClass="a.F" icon="AllIcons.X.H"/></extensions><depends>x</depends>""")
    val r = apply(xml, iconCtx) as Invalid
    assertEquals(2, r.problems.size)
    assertContains(r.problems[0], "<depends>")
    assertEquals(refusal("AllIcons.X.H", "<toolWindow> H"), r.problems[1])
  }

  @Test
  fun declaredPluginsAndModulesReachTheCheck() {
    val c = iconCtx.copy(availablePlugins = ctx.availablePlugins + "Git4Idea", availableModules = ctx.availableModules + "intellij.platform.vcs.dvcs")
    val xml = depOn("Git4Idea")
      .replace("</dependencies>", """<module name="intellij.platform.vcs.dvcs"/></dependencies>""")
      .replace("</idea-plugin>", """<actions><action id="b" class="a.B" icon="AllIcons.Nodes.Plugin"/></actions></idea-plugin>""")
    assertIs<Ok>(apply(xml, c))
    assertEquals(
      Triple("AllIcons.Nodes.Plugin", listOf("com.intellij.modules.platform", "Git4Idea"), listOf("intellij.platform.vcs.dvcs")),
      seen.single(),
    )
  }

  @Test
  fun defaultContextAcceptsAnyIcon() {
    assertIs<Ok>(apply(withExtension("""<toolWindow id="H" factoryClass="a.F" icon="AllIcons.Nope.Nope"/>""")))
  }

  @Test
  fun reflectiveRule() {
    assertTrue(DescriptorRules.isReflectiveIcon("AllIcons.Nodes.Plugin"))
    assertTrue(DescriptorRules.isReflectiveIcon("com.intellij.vcs.git.icons.GitIcons.Worktree"))
    assertTrue(DescriptorRules.isReflectiveIcon("Badge.Foo"))
    assertFalse(DescriptorRules.isReflectiveIcon("/icons/x.svg"))
    assertFalse(DescriptorRules.isReflectiveIcon("icons/x.svg"))
    assertFalse(DescriptorRules.isReflectiveIcon("x.svg"))
    assertFalse(DescriptorRules.isReflectiveIcon("AllIcons.X.svg"))
    assertFalse(DescriptorRules.isReflectiveIcon("/AllIcons.Nodes.Plugin"))
    assertFalse(DescriptorRules.isReflectiveIcon("Nope"))
    // as the platform rule has it: "Icons." and no leading / make a class field reference, even with a file extension
    assertTrue(DescriptorRules.isReflectiveIcon("icons/MyIcons.png"))
  }
}
