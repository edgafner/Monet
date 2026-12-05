package com.gafner.monet.descriptor

import com.gafner.monet.store.CustomizationId
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import javax.xml.parsers.ParserConfigurationException
import javax.xml.transform.TransformerException
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** Extension points that open the IDE to the network or to outside commands (spec §6.1). */
val REFUSED_EXTENSION_POINTS: Set<String> = setOf(
  "com.intellij.httpRequestHandler",
  "com.intellij.jbProtocolCommand",
  "com.intellij.appStarter",
)

/** The fixed Compose/Jewel dependency block (spec §6.2). */
val COMPOSE_MODULES: List<String> = listOf(
  "intellij.libraries.compose.runtime.desktop",
  "intellij.libraries.compose.foundation.desktop",
  "intellij.libraries.skiko",
  "intellij.platform.compose",
  "intellij.platform.jewel.foundation",
  "intellij.platform.jewel.ui",
  "intellij.platform.jewel.ideLafBridge",
)

/** What the rules need to know about this customization and this IDE. */
data class DescriptorContext(
  val id: CustomizationId,
  /** The apply counter written as `<version>`. */
  val version: Int,
  /** The running IDE's branch, e.g. `263`. */
  val ideBranch: String,
  val availablePlugins: Set<String>,
  val availableModules: Set<String>,
  val composeEnabled: Boolean,
  /**
   * Whether this IDE can load the reflective icon reference or packed path `ref`, given the plugins and modules the descriptor
   * declares. The default accepts every icon: only a new Apply checks icons (a vanished icon then shows as the generic one).
   */
  val iconExists: (ref: String, plugins: List<String>, modules: List<String>) -> Boolean = { _, _, _ -> true },
)

/** One extension the descriptor registers. [runsOnItsOwn]: it does work without the user asking (startup activities, preloaded services). */
data class ExtensionUse(
  val qualifiedName: String,
  val implementation: String?,
  val attributes: Map<String, String>,
  val runsOnItsOwn: Boolean,
)

sealed interface DescriptorResult {
  /**
   * @property xml the rewritten descriptor, engine fields set.
   * @property name the descriptor's name as Claude wrote it, without the `Customization: ` prefix (the [xml] has the prefix).
   */
  data class Ok(
    val xml: String,
    val name: String,
    val declaredPlugins: List<String>,
    val declaredModules: List<String>,
    val extensions: List<ExtensionUse>,
    val listeners: List<String>,
    val toolWindowIds: List<String>,
    val actionIds: List<String>,
  ) : DescriptorResult

  /** Every problem message starts with `refused: `. */
  data class Invalid(val problems: List<String>) : DescriptorResult
}

/**
 * The descriptor allowlist (spec §6.1). Claude writes `plugin.xml`; this parses it without DTDs, entities or XInclude,
 * keeps only the allowed elements, sets the engine-owned fields itself, and reports what the descriptor contributes.
 */
object DescriptorRules {
  private const val PLATFORM_PLUGIN = "com.intellij.modules.platform"
  private const val NAME_PREFIX = "Customization: "
  private const val XINCLUDE_NS = "http://www.w3.org/2001/XInclude"
  private const val CUSTOMIZATION_PREFIX = CustomizationId.PLUGIN_ID_PREFIX
  /** Our own plugin's id. `com.gafner.monet.c.` (with the trailing `.c.`) is the customizations' prefix, not this. */
  private const val MONET_PLUGIN_ID = "com.gafner.monet"

  /** Elements the engine writes itself; whatever Claude wrote for them is dropped without comment. */
  private val ENGINE_OWNED = setOf("id", "version", "vendor", "idea-version")

  private val RUNS_ON_ITS_OWN = setOf("com.intellij.postStartupActivity", "com.intellij.backgroundPostStartupActivity")
  private val SERVICES = setOf("com.intellij.applicationService", "com.intellij.projectService")

  /** Where Claude finds the icons this IDE ships. */
  const val ICONS_SITE = "https://intellij-icons.jetbrains.design/"

  /**
   * The platform's own rule (263 `ImageDataByPathLoader.isReflectivePath`): a reference such as `AllIcons.Nodes.Plugin` is
   * read from an icon class's field; everything else is a resource path, with or without a leading `/`.
   */
  fun isReflectiveIcon(ref: String): Boolean =
    !ref.startsWith("/") && !ref.endsWith(".svg") &&
      (ref.contains("Icons.") || ref.startsWith("AllIcons.") || ref.startsWith("Badge."))

  fun apply(rawXml: String, ctx: DescriptorContext): DescriptorResult {
    val doc = try {
      parse(rawXml)
    } catch (e: SAXParseException) {
      return Invalid(listOf(parseProblem(e)))
    } catch (e: SAXException) {
      return Invalid(listOf(parseProblem(e)))
    } catch (e: IOException) {
      return Invalid(listOf("refused: not well-formed XML: ${e.message}"))
    } catch (e: ParserConfigurationException) {
      return Invalid(listOf("refused: not well-formed XML: ${e.message}"))
    } catch (e: IllegalArgumentException) {
      return Invalid(listOf("refused: not well-formed XML: ${e.message}"))
    }

    val problems = mutableListOf<String>()
    val root = doc.documentElement
    if (root.localName != "idea-plugin") {
      return Invalid(listOf("refused: the root element must be <idea-plugin>, not <${root.nodeName}>"))
    }

    for (i in 0 until root.attributes.length) {
      val a = root.attributes.item(i)
      val n = a.nodeName
      if (isNamespaceAttr(a)) continue // reported by checkEverywhere
      problems += "refused: attribute $n on <idea-plugin> (the engine writes those itself)"
    }
    checkEverywhere(root, problems)

    var name: String? = null
    val kept = mutableListOf<Element>()
    val plugins = linkedSetOf<String>()
    val modules = linkedSetOf<String>()
    val extensions = mutableListOf<ExtensionUse>()
    val listeners = mutableListOf<String>()
    val toolWindowIds = mutableListOf<String>()
    val actionIds = mutableListOf<String>()
    val icons = mutableListOf<IconUse>()

    for (el in root.childElements()) {
      if (isXInclude(el)) continue // already reported by checkEverywhere
      when (val n = el.localName) {
        in ENGINE_OWNED -> Unit
        "name" -> if (name == null) name = el.textContent.trim()
        "description", "resource-bundle" -> kept += el
        "extensions" -> { kept += el; readExtensions(el, extensions, toolWindowIds, icons, problems) }
        "actions" -> { kept += el; readActions(el, actionIds, icons, problems) }
        "applicationListeners", "projectListeners" -> { kept += el; readListeners(el, listeners, problems) }
        "dependencies" -> readDependencies(el, plugins, modules, problems)
        "depends" ->
          problems += if (el.hasAttribute("config-file")) {
            "refused: <depends config-file=\"${el.getAttribute("config-file")}\"> would load a second descriptor"
          } else {
            "refused: <depends> is not allowed; declare it in <dependencies> with <plugin id>"
          }
        "content" -> problems += "refused: <content> (content modules) is not allowed"
        "module" ->
          problems += if (el.hasAttribute("value")) "refused: <module value> declares an alias and is not allowed" else "refused: <module> is not allowed here; use <dependencies>"
        else -> problems += "refused: <$n> is not allowed in a customization descriptor"
      }
    }

    val shownName = name.orEmpty().trim().removePrefix("Customization:").trim()
    if (shownName.isEmpty()) problems += "refused: the descriptor needs a non-empty <name>"

    // dependencies: the engine adds the platform; everything else has to exist in this IDE
    plugins.add(PLATFORM_PLUGIN)
    val composeUsed = modules.any { it in COMPOSE_MODULES }
    if (composeUsed && !ctx.composeEnabled) problems += "refused: this customization uses Compose, but the Compose UI plugin is disabled in this IDE"
    for (p in plugins) {
      if (p != PLATFORM_PLUGIN && p !in ctx.availablePlugins) problems += "refused: this customization needs the plugin $p, which this IDE does not have"
    }
    for (m in modules) {
      if (m in COMPOSE_MODULES && !ctx.composeEnabled) continue // reported once above
      if (m !in ctx.availableModules) problems += "refused: this customization needs the module $m, which this IDE does not have"
    }

    // icons last, and even when there are other problems, so Claude gets every refusal in one round
    val pluginList = plugins.toList()
    val moduleList = modules.toList()
    for (icon in icons) {
      if (!ctx.iconExists(icon.ref, pluginList, moduleList)) problems += iconRefusal(icon)
    }

    if (problems.isNotEmpty()) return DescriptorResult.Invalid(problems.distinct())

    val orderedPlugins = plugins.toList()
    val orderedModules = modules.toList()
    rebuild(doc, root, ctx, shownName, orderedPlugins, orderedModules, kept)
    val xml = try {
      serialize(doc)
    } catch (e: TransformerException) {
      return Invalid(listOf("refused: not well-formed XML: ${e.message}"))
    } catch (e: IllegalArgumentException) {
      return Invalid(listOf("refused: not well-formed XML: ${e.message}"))
    }
    return DescriptorResult.Ok(
      xml = xml,
      name = shownName,
      declaredPlugins = orderedPlugins,
      declaredModules = orderedModules,
      extensions = extensions,
      listeners = listeners,
      toolWindowIds = toolWindowIds,
      actionIds = actionIds,
    )
  }

  private fun Invalid(problems: List<String>) = DescriptorResult.Invalid(problems)

  /**
   * The trimmed text of the first `<name>` directly under `<idea-plugin>` in [rawXml], read with the same safe parser as
   * [apply]; null when the XML cannot be read, has another root, or has no non-blank name. For showing, not for checking.
   */
  fun nameOf(rawXml: String): String? {
    val root = try {
      parse(rawXml).documentElement
    } catch (_: SAXException) {
      return null
    } catch (_: IOException) {
      return null
    } catch (_: ParserConfigurationException) {
      return null
    } catch (_: IllegalArgumentException) {
      return null
    }
    if (root.localName != "idea-plugin") return null
    return root.childElements().firstOrNull { it.localName == "name" }?.textContent?.trim()?.takeIf { it.isNotEmpty() }
  }

  // ---- parsing ----

  private fun parse(rawXml: String): Document {
    val factory = DocumentBuilderFactory.newDefaultInstance()
    factory.isNamespaceAware = true
    factory.isXIncludeAware = false
    factory.isExpandEntityReferences = false
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
    val builder = factory.newDocumentBuilder()
    builder.setEntityResolver { _, _ -> InputSource(StringReader("")) } // never fetch anything
    builder.setErrorHandler(null) // fatal errors still throw; no noise on stderr
    return builder.parse(InputSource(StringReader(rawXml.removePrefix("﻿").trimStart())))
  }

  private fun parseProblem(e: SAXException): String {
    val msg = e.message.orEmpty()
    return if (msg.contains("DOCTYPE")) {
      "refused: DOCTYPE and entity declarations are not allowed in a descriptor"
    } else {
      "refused: not well-formed XML: $msg"
    }
  }

  // ---- checks ----

  private fun isNamespaceAttr(a: Node) =
    a.nodeName == "xmlns" || a.nodeName.startsWith("xmlns:") || a.prefix != null || a.namespaceURI != null

  private fun isXInclude(el: Element) = el.namespaceURI == XINCLUDE_NS || el.nodeName.startsWith("xi:")

  /** Things that are refused wherever they sit in the tree. */
  private fun checkEverywhere(root: Element, problems: MutableList<String>) {
    fun walk(el: Element) {
      if (isXInclude(el)) problems += "refused: xi:include is not allowed (<${el.nodeName}>)"
      if (el.prefix != null || el.namespaceURI != null) problems += "refused: XML namespaces are not allowed: <${el.nodeName}>"
      for (i in 0 until el.attributes.length) {
        val a = el.attributes.item(i)
        if (isNamespaceAttr(a)) problems += "refused: XML namespaces are not allowed: ${a.nodeName} on <${el.nodeName}>"
      }
      if (el.hasAttribute("overrides")) {
        problems += "refused: overrides is not allowed (on <${el.nodeName}>): it would replace something that is not ours"
      }
      el.childElements().forEach(::walk)
    }
    walk(root)
  }

  private fun readDependencies(el: Element, plugins: MutableSet<String>, modules: MutableSet<String>, problems: MutableList<String>) {
    for (d in el.childElements()) {
      if (isXInclude(d)) continue
      when (d.localName) {
        "plugin" -> {
          val pid = d.getAttribute("id").trim()
          when {
            pid.isEmpty() -> problems += "refused: <plugin> in <dependencies> needs an id"
            pid.startsWith(CUSTOMIZATION_PREFIX, ignoreCase = true) -> problems += "refused: dependency on another customization ($pid)"
            // Our own plugin unloads and updates on its own; a customization tied to it would be unloaded with it.
            pid.equals(MONET_PLUGIN_ID, ignoreCase = true) -> problems += "refused: a customization cannot depend on Monet itself"
            else -> plugins += pid
          }
        }
        "module" -> {
          val mn = d.getAttribute("name").trim()
          if (mn.isEmpty()) problems += "refused: <module> in <dependencies> needs a name" else modules += mn
        }
        else -> problems += "refused: <${d.nodeName}> in <dependencies>; only <plugin id> and <module name> are allowed"
      }
    }
  }

  private fun readExtensions(
    el: Element,
    out: MutableList<ExtensionUse>,
    toolWindowIds: MutableList<String>,
    icons: MutableList<IconUse>,
    problems: MutableList<String>,
  ) {
    val ns = el.getAttribute("defaultExtensionNs").trim()
    if (ns.isEmpty()) {
      problems += "refused: use <extensions defaultExtensionNs=\"…\"> with named elements (legacy xmlns or a bare <extensions> is not allowed)"
      return
    }
    for (e in el.childElements()) {
      if (isXInclude(e)) continue
      if (e.hasAttribute("point")) {
        problems += "refused: use <extensions defaultExtensionNs=\"…\"> with named elements, not point=\"${e.getAttribute("point")}\" on <${e.nodeName}>"
        continue
      }
      val qn = "$ns.${e.localName}"
      if (qn in REFUSED_EXTENSION_POINTS) {
        problems += "refused: extension point $qn opens the IDE to the network or to outside commands"
        continue
      }
      val attrs = linkedMapOf<String, String>()
      for (i in 0 until e.attributes.length) {
        val a = e.attributes.item(i)
        if (a.nodeName == "xmlns" || a.nodeName.startsWith("xmlns:")) continue
        attrs[a.nodeName] = a.nodeValue
      }
      val impl = listOf("implementation", "implementationClass", "serviceImplementation", "class", "instance", "factoryClass").firstNotNullOfOrNull { attrs[it] }
      val own = qn in RUNS_ON_ITS_OWN || (qn in SERVICES && attrs["preload"]?.equals("false", ignoreCase = true) == false)
      out += ExtensionUse(qn, impl, attrs, own)
      if (qn == "com.intellij.toolWindow") attrs["id"]?.takeIf { it.isNotBlank() }?.let { toolWindowIds += it }
      iconOf(e)?.let { icons += it }
    }
  }

  /** What may sit directly under `<actions>`, and inside an `<action>` or `<group>` (nothing else: `<prohibit>`, `<unregister>` and friends change other plugins' or the IDE's actions). */
  private val ACTIONS_TOP = setOf("action", "group", "reference", "separator")
  private val ACTION_CHILDREN = setOf(
    "add-to-group", "keyboard-shortcut", "keyboard-gesture-shortcut", "mouse-shortcut", "override-text", "synonym", "abbreviation",
    "reference", "separator", "action", "group",
  )

  /**
   * What a TOP-LEVEL `<reference>` may hold: only `<add-to-group>` (it puts an existing action into a group, and the IDE takes
   * it out again when the customization unloads). A `<reference>` inside a group adds the action there already and holds nothing.
   */
  private val TOP_REFERENCE_CHILDREN = setOf("add-to-group")

  /** An `icon` attribute to check, and the element it sits on as `<tag> id` (or `<tag>` when there is no id). */
  private data class IconUse(val ref: String, val element: String)

  /** Claude acts on this text, so a path is told where files come from, and a class field reference with a / how a file is written. */
  private fun iconRefusal(icon: IconUse): String {
    val head = "refused: icon \"${icon.ref}\" on ${icon.element}"
    if (!isReflectiveIcon(icon.ref)) {
      return "$head names no file of this customization's resources/ folder (resources/icons/x.svg is written " +
        "icon=\"/icons/x.svg\"); or use an AllIcons reference from $ICONS_SITE"
    }
    val refusal = "$head is not an icon of this IDE; use an AllIcons reference from $ICONS_SITE"
    return if ('/' !in icon.ref) refusal
    else "$refusal; the IDE reads it as an icon class field: a file of your own is written with a leading / (icon=\"/icons/x.svg\")"
  }

  private fun iconOf(e: Element): IconUse? {
    val ref = e.getAttribute("icon")
    if (ref.isBlank()) return null
    val id = e.getAttribute("id").trim()
    return IconUse(ref, if (id.isEmpty()) "<${e.localName}>" else "<${e.localName}> $id")
  }

  private fun readActions(el: Element, actionIds: MutableList<String>, icons: MutableList<IconUse>, problems: MutableList<String>) {
    fun walk(e: Element, allowed: Set<String>, topLevel: Boolean) {
      if (isXInclude(e)) return
      val n = e.localName
      if (n !in allowed) {
        problems += if (n == "unregister") {
          "refused: <unregister> removes an action, and the IDE does not restore it when the customization is removed"
        } else {
          "refused: <${e.nodeName}> is not allowed in <actions>"
        }
        return
      }
      when {
        n == "action" || n == "group" -> {
          val aid = e.getAttribute("id").trim()
          if (aid.isEmpty()) problems += "refused: $n without id (every <action> and <group> needs an id)" else actionIds += aid
          iconOf(e)?.let { icons += it }
          e.childElements().forEach { walk(it, ACTION_CHILDREN, topLevel = false) }
        }
        n == "reference" && topLevel -> e.childElements().forEach { walk(it, TOP_REFERENCE_CHILDREN, topLevel = false) }
        // A separator added to another group by <add-to-group> is never taken out of that group when the customization
        // unloads (263 registers it with no owner), so it would stay in the IDE's menu for good.
        n == "separator" && e.childElements().any { it.localName == "add-to-group" } ->
          problems += "refused: <add-to-group> inside <separator> is not allowed: the IDE never removes that separator when the customization is removed"
        else -> e.childElements().forEach { walk(it, emptySet(), topLevel = false) }
      }
    }
    el.childElements().forEach { walk(it, ACTIONS_TOP, topLevel = true) }
  }

  private fun readListeners(el: Element, listeners: MutableList<String>, problems: MutableList<String>) {
    for (l in el.childElements()) {
      if (isXInclude(l)) continue
      val cls = l.getAttribute("class").trim()
      when {
        l.localName != "listener" -> problems += "refused: <${l.nodeName}> in <${el.nodeName}>; only <listener> is allowed"
        cls.isEmpty() -> problems += "refused: <listener> in <${el.nodeName}> needs a class"
        else -> listeners += cls
      }
    }
  }

  // ---- writing ----

  private fun rebuild(
    doc: Document,
    root: Element,
    ctx: DescriptorContext,
    shownName: String,
    plugins: List<String>,
    modules: List<String>,
    kept: List<Element>,
  ) {
    while (root.firstChild != null) root.removeChild(root.firstChild)
    fun text(tag: String, value: String) = doc.createElement(tag).also { it.textContent = value }

    root.appendChild(text("id", ctx.id.pluginId))
    root.appendChild(text("name", NAME_PREFIX + shownName))
    root.appendChild(text("version", ctx.version.toString()))
    root.appendChild(text("vendor", "Monet"))
    root.appendChild(
      doc.createElement("idea-version").also {
        it.setAttribute("since-build", ctx.ideBranch)
        it.setAttribute("until-build", "${ctx.ideBranch}.*")
        it.setAttribute("strict-until-build", "${ctx.ideBranch}.*")
      },
    )
    root.appendChild(
      doc.createElement("dependencies").also { deps ->
        plugins.forEach { p -> deps.appendChild(doc.createElement("plugin").also { it.setAttribute("id", p) }) }
        modules.forEach { m -> deps.appendChild(doc.createElement("module").also { it.setAttribute("name", m) }) }
      },
    )
    kept.forEach { stripBlankText(it); root.appendChild(it) }
  }

  /** Indentation text between child elements would be doubled by the indenting serializer. */
  private fun stripBlankText(el: Element) {
    if (el.childElements().isNotEmpty()) {
      var c = el.firstChild
      while (c != null) {
        val next = c.nextSibling
        if (c.nodeType == Node.TEXT_NODE && c.textContent.isBlank()) el.removeChild(c)
        c = next
      }
    }
    el.childElements().forEach(::stripBlankText)
  }

  private fun serialize(doc: Document): String {
    doc.xmlStandalone = true
    val t = TransformerFactory.newDefaultInstance().apply {
      setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
      setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
      setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "")
    }.newTransformer()
    t.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    t.setOutputProperty(OutputKeys.INDENT, "yes")
    t.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2")
    val out = StringWriter()
    t.transform(DOMSource(doc), StreamResult(out))
    return out.toString()
  }

  private fun Element.childElements(): List<Element> {
    val result = mutableListOf<Element>()
    var c = firstChild
    while (c != null) {
      if (c.nodeType == Node.ELEMENT_NODE) result += c as Element
      c = c.nextSibling
    }
    return result
  }
}
