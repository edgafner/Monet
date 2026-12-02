# Live IDE UI from Claude Code: research findings

> **Note (2026-11-30):** the error pool (`MessagePool`, `DialogAppender`) and the zip-cache eviction (`ZipFilePool`, `dropFromClassLoaderPool`) described in §18 are replaced by the root-logger tap with `PluginUtil.findPluginId` and by a unique jar name per build, see docs/superpowers/specs/2026-11-30-internal-api-reduction-design.md

Date: 2026-11-25
Goal: a **Claude Code plugin** (not a JetBrains plugin) that lets Claude Code users say
"create a button…", "create a tool window…" and see that UI appear live in their running JetBrains IDE.

Machine checked: IntelliJ IDEA **2026.3.1 (263.8311.30)**, with RustRover 2026.3 also installed.

> **Note (2026-11-27):** the goal line above and TL;DR items 2 and 4 describe the starting point. The direction
> changed during the research: we build **our own IDE plugin plus a Claude Code plugin it installs**, with no
> dependency on LivePlugin (sections 7–13). The design is in
> `docs/superpowers/specs/2026-11-27-live-ide-customizations-design.md`.

---

## TL;DR

1. **Kotlin Notebook can't be the runtime.** JetBrains sunset it in 2026.2. It was unbundled from IDEA, and JetBrains
   publishes **no compatible plugin for 2026.3+**. The user's IDE is 2026.3.1, so the notebook path is dead there.
   Its *ideas* are still worth reusing: a disposable tied to each run, `runInEdt`, `registerExtension`, `loadPlugins`.
2. **LivePlugin is the only maintained in-IDE runtime, and it now has MCP.** v0.12.x (Oct–Nov 2026) adds an
   MCP toolset to the IDE's built-in MCP server: `run_live_plugin`, `unload_live_plugin`, `list_ide_errors`,
   `read_ide_log`, `find_ide_actions`, `run_ide_action`, `get_intellij_source_code_path`, and more.
   It's **off by default** (opt-in setting + IDE restart).
3. **The built-in JetBrains MCP server can't run code.** It has file, search, refactor, run-config, terminal and VCS tools.
   `execute_tool` only dispatches to other MCP tools by name. A Claude plugin can't put UI on screen with it alone.
4. **A Claude Code plugin can't ship the IDE-side runtime.** It can ship skills, commands, agents, hooks and MCP config.
   So it **depends on LivePlugin being installed** (or a future companion IDE plugin, which is out of scope).
5. **`resolve_intellij_platform_sources` works, but it answers a different question.** It returns the sources of the
   *project's target* platform (here 262), only for an IJPGP 2.x plugin project. Live UI runs against the
   *running IDE* (263.8311.30). `javap` on the running IDE's own jars gives exact signatures for any user, any project.

---

## 1. Kotlin Notebook × IntelliJ Platform

Source: the forum thread (Jakub Chrzanowski, 2025-08-06), the Platform blog post and the SDK docs page.

**What it was:** a Kotlin Notebook in **Run in IDE Process** mode with `%use intellij-platform` executes
Platform code inside the running IDE (available since 2025.2).

**API surface (worth copying as a vocabulary):**

| Helper / variable | Purpose |
|---|---|
| `runInEdt { }` | run on EDT, exceptions shown under the cell |
| return a Swing / Kotlin UI DSL component from a cell | renders it, fully interactive |
| `notebookDisposable` | lifetime of everything the notebook registered (`Disposer.register(notebookDisposable, …)`) |
| `loadPlugins("Git4Idea", "com.intellij.java")` | only the core platform is on the classpath by default |
| `registerExtension(EP_NAME, impl)` | register extensions without `plugin.xml` |
| `currentProject()`, `currentEditor()` | context access |
| `productInfo`, `idePath`, `ide`, `pluginManager`, `pluginRepository` | IDE introspection |

Examples in the post: a custom AI Assistant `ChatAgent`, `UIThemeProvider`, a `CopyPastePreProcessor`, a disposable tool window.
Ideas JetBrains listed for the future: AI-assisted conversion of a notebook to a real plugin ("use Junie to convert it"),
and Compose/Jewel rendering.

**Status: sunset** ([Kotlin Notebook Sunset](https://blog.jetbrains.com/idea/2026/06/kotlin-notebook-sunset/), Marco Behler, June 2026):
- 2026.1 and earlier: bundled.
- 2026.2: unbundled. The Marketplace plugin works with 2026.2 but isn't maintained.
- **2026.3+: "JetBrains won't publish a compatible plugin."** Future development happens only in the open-source repo
  ([Kotlin/kotlin-notebook-intellij-platform](https://github.com/Kotlin/kotlin-notebook-intellij-platform)).
- The stated reason: *"AI tools have changed how developers explore code, prototype, and iterate."*
  That leaves a gap that an AI-driven live-UI plugin fills directly.

Forum thread note: in the replies, the user (jgafner) already compared it to LivePlugin. Jakub said the notebook's goal is
"prototyping and experimenting, not replacing plugins", and that notebooks can be "input for AI tools when implementing a
feature in a real plugin project".

---

## 2. LivePlugin (dkandalov/live-plugin)

- **Version** 0.12.1 (2026-11-10). Last push 2026-11-15 (JDK 25 support). `since-build="2026.1"`. Apache-2.0. ~950★.
- Ships its own Kotlin compiler (2.4.21). Scripts are `plugin.kts` (Kotlin) or `plugin.groovy`.
- **Storage:** `<IDE config dir>/live-plugins/<plugin-id>/plugin.kts`
  (macOS: `~/Library/Application Support/JetBrains/<Product><Version>/live-plugins/`).
  Project-local plugins go in `<project>/.live-plugins/<plugin-id>/`.
- **Implicit script variables:** `project` (nullable), `pluginDisposable`, `pluginPath`, `isIdeStartup`.
- **Reload semantics:** on each run, it disposes the previous `pluginDisposable` on EDT, creates a new classloader,
  compiles, and runs the script on EDT. So re-running a script cleanly replaces its UI.
  Known limits: `final` fields, and IDE APIs not designed to be re-initialised.
- **Persistence:** created UI disappears on IDE restart unless "Run Plugins on IDE Start" is on.

### UI-relevant Kotlin API (`liveplugin` package)

| Function | Creates |
|---|---|
| `registerAction(id, keyStroke?, actionGroupId?, positionInGroup) { event -> }` | an action / menu item / shortcut (e.g. `actionGroupId = "ToolsMenu"`; see `ActionGroupIds`) |
| `registerEditorAction(...)` | an editor write action |
| `registerIdeToolWindow(id, anchor) { project -> JComponent }` | a tool window in **every** open project frame |
| `registerProjectToolWindow(id, component, anchor)` | a tool window in the current project; **fails if `project == null`** |
| `Project.registerToolWindow(id, component, disposable, anchor)` | lower-level tool window registration |
| `registerWidget(...)` | a status bar widget |
| `PopupActionGroup(name, actions…)`, `ActionGroup.createPopup(...)` | popup menus |
| `show(message)` | a balloon notification |
| `newDisposable {}`, `Disposable.whenDisposed {}`, `registerParent(...)` | lifetime helpers |

Other built-in actions: **Package Plugin as Zip** and **Share Plugin as Gist**. These are a ready "promote / share" path.

### LivePlugin MCP toolset (new in 0.12.0, Oct 2026)

Registered through `<mcpServer.mcpToolset implementation="liveplugin…LivePluginToolset"/>` as an optional dependency on
`com.intellij.mcpServer`, so the tools appear **inside the JetBrains IDE's own MCP server**.
That's the same server Claude Code already talks to as `idea` / `rustrover`.

Enable: LivePlugin settings → **Expose LivePlugin Tools via MCP** (off by default) → restart → check
*Settings | Tools | MCP Server | Exposed Tools*.

| Tool | Use for live UI |
|---|---|
| `list_live_plugins` | ids (= folder names) |
| `run_live_plugin(plugin_id)` | compile + (re)load. **Returns compile/run errors as text**, which closes the agent loop |
| `unload_live_plugin(plugin_id)` | remove the UI (disposes `pluginDisposable`) |
| `list_ide_errors` / `clear_ide_errors` | exceptions thrown later, e.g. when the button is clicked |
| `read_ide_log(filter, tail_lines)` | `idea.log` tail / grep |
| `list_notifications` | verify a `show()` balloon appeared |
| `find_ide_actions(text_regex)` / `run_ide_action(action_id)` | find and **click** the new action to smoke-test it |
| `get_intellij_source_code_path` | points the agent at a local intellij-community clone (configured in LivePlugin) |

**Gaps that matter for us:**
- There's **no "create/write plugin" tool**. The agent writes `plugin.kts` to disk itself, so it must know the IDE's
  `live-plugins` path (or use a project-local `.live-plugins/`).
- `run_live_plugin` takes the project from the MCP call context. With several projects open, `project` can be null,
  so prefer `registerIdeToolWindow` or handle null.
- Split mode / remote development: not mentioned anywhere (no issues either). Untested risk.
- Tool name prefix depends on what the user named the MCP server (`mcp__idea__…`, `mcp__rustrover__…`).
  A Claude plugin must find tools by suffix, not hard-code a prefix.

### State on this machine
- LivePlugin is installed **only in RustRover 2026.3**. It has 4 Groovy examples (`hello-world`, `ide-actions`,
  `popup-menu`, `text-editor`). Its MCP tools aren't exposed, and the `rustrover` MCP server was down at the time of checking.
- **IntelliJ IDEA 2026.3.1: LivePlugin isn't installed**, so `run_live_plugin` isn't among the `mcp__idea__*` tools.
- Kotlin Notebook: not installed in any IDE.

---

## 3. JetBrains built-in MCP server

Bundled `mcpserver-plugin`. Toolsets in the platform sources (`com/intellij/mcpserver/toolsets/**`):
File, Read, Search, CodeInsight, Analysis, Execution (run configurations), Formatting, Refactoring, Patch, VCS,
Terminal, Universal.

- `UniversalToolset` → `execute_tool`: "invoke specific IDE MCP tool dynamically". It's a **dispatcher, not a code evaluator**.
- No script-engine / Kotlin-eval tool exists. → **Live UI needs a third-party toolset (LivePlugin) or a companion IDE plugin.**
- Each IDE runs its own server on its own port (here IDEA `:64342`, RustRover `:64522`). The user wires it into
  Claude Code (`~/.claude.json` → `mcpServers.idea`). A Claude plugin shouldn't hard-code ports in a bundled `.mcp.json`.
- Other plugins can add tools via the `com.intellij.mcpServer.mcpToolset` EP (that's how LivePlugin, Plugin DevKit,
  AZD and JirAI tools show up as `mcp__idea__*`).

---

## 4. `resolve_intellij_platform_sources` (Plugin DevKit 263.7307.363+)

**Tested on this repo** (`projectPath=<repo>`):

- Returned **1 PLATFORM** archive, `idea-262.11879.100-sources.jar` (the project's target platform), and
  **34 LIBRARY** archives (ide-starter + products, driver, test-framework, codeowners, …). No `API` archive.
- `mcp__idea__read_file("<archive>!/com/intellij/openapi/wm/RegisterToolWindowTask.kt")` **works** and returns numbered source.
- `unzip -l <archive> | grep mcpserver/toolsets` was how the built-in MCP toolsets were found (search tools don't index archives).

**Fit for the live-UI use case:**

| Concern | Finding |
|---|---|
| Needs an IJPGP 2.x plugin project open | Most Claude Code users asking for "a button" have a normal project open, so the tool returns nothing useful |
| Version | Gives the **project's target** (262.11879.100). Live code runs in the **running IDE** (263.8311.30). Mismatch |
| Reading the IDE install directly | `read_file` **refuses** paths outside project/library/SDK roots: `…/IntelliJ IDEA.app/Contents/lib/intellij.platform.ide.jar!/…ToolWindowManager.class` fails |

**What does give running-IDE truth:**

| Method | Exact build? | Works without a plugin project? | Notes |
|---|---|---|---|
| `javap -cp "<IDE>/Contents/lib/<jar>" <FQN>` | ✅ 263.8311.30 | ✅ | Tested: full `ToolWindowManager` signatures. Needs a JDK `javap` (the IDE's bundled JBR has none). Find the jar with `unzip -l` |
| Gradle-cache sources jar, nearest build | ≈ (263.7307.200 here) | ✅ if cached | Bodies + KDoc; the loop from the user's note works |
| `resolve_intellij_platform_sources` + `read_file` | project target | ❌ | Best for plugin developers whose target = running build |
| LivePlugin `get_intellij_source_code_path` | ❌ (master clone) | ✅ | Needs a manual clone + setting |
| Download `idea-<build>-sources.jar` for the running build | ✅ | ✅ | Not tested |

Suggested lookup ladder for a skill: (1) the sources tool, if its PLATFORM build == running build →
(2) `javap` on the running IDE's jars for signatures → (3) the nearest cached sources jar for bodies/KDoc →
(4) the LivePlugin source path.

---

## 5. Runtime options compared (what actually executes the UI code inside the IDE)

| Option | Works on 2026.3? | Agent-drivable? | Verdict |
|---|---|---|---|
| **LivePlugin + its MCP toolset** | ✅ (since 2026.1) | ✅ run / unload / errors / log / click | **Only viable off-the-shelf runtime** |
| LivePlugin without MCP | ✅ | ½: agent writes `plugin.kts`, the user presses Run (Ctrl/Cmd+Shift+L) | Degraded fallback |
| Kotlin Notebook "Run in IDE Process" | ❌ no 2026.3 build | ½: cells, no MCP | Dead for current IDEs |
| IDE Scripting Console | ✅ | ❌ no remote entry point | Manual only |
| Companion JetBrains plugin with an eval MCP tool | ✅ | ✅ | Excluded: the goal is a *Claude* plugin |
| IDE Starter driver / Remote Robot | test IDEs only | ✅ | Not for the user's live IDE |

---

## 6. What a Claude Code plugin can contain

- `.claude-plugin/plugin.json` (+ `marketplace.json` for distribution).
- `skills/<name>/SKILL.md` + reference files: the LivePlugin UI cookbook, the API-lookup ladder, gotchas
  (EDT, disposables, null project, `ActionGroupIds`).
- `commands/*.md`: slash commands (e.g. `/live-ui …`, a setup/doctor check).
- `agents/*.md`: e.g. an agent that verifies the UI (runs it, reads errors, clicks the action).
- `hooks/hooks.json`: e.g. after a `Write` to `live-plugins/**/plugin.kts`, remind or trigger a run.
- `.mcp.json`: possible, but IDE MCP ports are per-IDE and dynamic, so it's better to rely on the user's existing IDE MCP wiring.

It **can't** install or configure LivePlugin, or toggle "Expose LivePlugin Tools via MCP". A setup/doctor step has to
detect that and guide the user.

---

## 7. Follow-up checks (own IDE plugin instead of depending on LivePlugin)

- **The IDE already has a script engine host:** `com.intellij.ide.script.IdeScriptEngineManager` (present in 263 sources;
  it backs *Tools | IDE Scripting Console*). `getEngineByFileExtension("kts", classLoader)` returns an `IdeScriptEngine`
  supplied by a language plugin (Kotlin / Groovy). No `@ApiStatus.Internal` on the class.
  → An own runtime could **reuse the IDE's Kotlin script engine instead of bundling a Kotlin compiler** like LivePlugin does.
  *Not yet verified:* that the Kotlin engine is registered in 2026.3, how fast it compiles, and the classpath it sees. Needs a spike.
- **The Claude Code CLI can install plugins non-interactively** (`claude` 2.1.332):
  `claude plugin marketplace add <URL | path | GitHub repo>` and `claude plugin install <plugin>@<marketplace>`.
  → An IDE plugin could set up its Claude plugin on the user's click, including from a **local marketplace directory
  bundled inside the IDE plugin**, which keeps skills and runtime in version lockstep.

---

## 8. LivePlugin capability inventory (from a shallow clone of `master`, v0.12.1)

A script has the **whole IDE classpath**, so in principle it can call any IntelliJ API by hand.
The list below is what LivePlugin **ships helpers or examples for**. The Groovy API (`PluginUtil.groovy`) is much richer than the Kotlin one.

| Area | Kotlin helper (`liveplugin` pkg) | Groovy helper (`PluginUtil`) | Example |
|---|---|---|---|
| Actions / menu items / shortcuts | `registerAction`, `registerEditorAction`, `AnAction {}` | `registerAction`, `assignKeyStroke`, `unregisterAction`, `wrapAction` / `unwrapAction` (intercept existing actions), `registerActionListener`, `allActions`, `findAllActions` | `ide-actions` (both) |
| Popup menus | `PopupActionGroup`, `createPopup` | `showPopupMenu(map)`, `createNestedActionGroup`, `showPopupSearch` | `popup-menu` (both), `popup-search` (Groovy) |
| **Tool windows** | `registerIdeToolWindow`, `registerProjectToolWindow`, `Project.registerToolWindow` (content = any `JComponent`) | `registerToolWindow`, `unregisterToolWindow` | `tool-window` (**Groovy only**) |
| Status bar widgets | `registerWidget` (text-only presentation) | `registerWidget`, `updateWidget`, `unregisterWidget`, `findWidget` | `toolbar-widget` (Groovy) |
| Notifications / output | `show`, `Project.showInConsole` | `show`, `log`, `showInConsole`, console filters/listeners | `hello-world` |
| Intentions / inspections | `registerIntention`, `registerInspection` | same, plus unregister | `java-/kotlin-inspection`, `java-/kotlin-intention` |
| Editor / text | `Document.executeCommand`, `AnActionEvent.editor/psiFile/…`, `Project.currentEditor/currentFile/…` | `runDocumentWriteAction`, `replace(regex)`, `transformSelectedText`, editor listeners | `text-editor` (both) |
| Project / files | `registerProjectOpenListener`, `registerProjectListener` | `allFilesIn`, `findFileByName`, `sourceRootsIn`, `vcsRootsIn`, `openInEditor` | `project-files-stats` (Groovy) |
| Build / test / VCS events | — | `compile`, compilation, unit-test and VCS listeners, `executeRunConfiguration` | — |
| Threads / lifecycle | `runOnEdt`, `runWithReadLock`, `runOnEdtWithWriteLock`, `runBackgroundTask`, `newDisposable` | `invokeOnEDT`, `doInBackground`, `doInModalMode`, `newGlobalVar` | — |
| Misc | `openInBrowser`, `openInIdeBrowser`, `runShellCommand`, reflection helpers | `execute` (shell), `inspect(obj)` (object inspector UI), `openInBrowser` | `misc-util`, `additional-classpath`, `multiple-src-files` |

**No helper, and no example** (possible only with raw IntelliJ API written by hand): dialogs and forms (Kotlin UI DSL),
Settings pages (`Configurable`), custom editor tabs (`FileEditorProvider`), gutter icons / line markers, inlays /
code vision, editor floating toolbars, Search Everywhere contributors, project view decorations, run configurations,
completion contributors, Compose/Jewel UI, themes, persistent state across restarts (beyond "Run on IDE start"),
and anything that needs a `plugin.xml`-only extension point registered dynamically.

**For an agent:** the 10 MCP tools (section 2) can run, unload, read errors and logs, and find and click actions.
They **can't**: accept code directly (it must be written to disk first), list or describe the UI a script created,
screenshot or inspect the created component, or persist and enable UI across restarts.

---

## 9. Feasibility of the "wider" capabilities (checked against 263 sources and the 2026.3.1 install)

Target capabilities (user, 2026-11-25): dialogs and forms, Settings pages, custom editor tabs, gutter icons and inlays,
floating editor toolbars, Search Everywhere entries, project view decorations, Compose/Jewel UI, themes,
and UI that survives a restart.

- Most of these are **`plugin.xml` extension points**: `applicationConfigurable`, `fileEditorProvider`,
  `codeInsight.lineMarkerProvider` and inlay providers, `editorFloatingToolbarProvider`, `searchEverywhereContributor`,
  `projectViewNodeDecorator`, `themeProvider` (7 of the 10). Dialogs/forms and Compose panels are plain code.
  Persistence is a separate concern.
- Public install-and-load path? **None.** `PluginInstaller.installFromDisk` / `installAndLoadDynamicPlugin` are also
  `@ApiStatus.Internal` in 263.
- Runtime registration: `ExtensionPoint.registerExtension(ext, disposable)` exists but is **`@TestOnly`** in 263.
  (Kotlin Notebook's `registerExtension()` helper relied on this kind of call.)
- Alternative: generate a tiny real plugin and load it without restart via `DynamicPlugins.loadPlugin/unloadPlugin`.
  That object is **`@ApiStatus.Internal`**. It survives restart for free (it's an installed plugin), and unloading
  can fail if classes leak, which then needs a restart.
- → **Both runtime paths touch non-public API.** The Marketplace verifier will report it. Choosing between them is an approach decision.
- Compose: the IDE ships `intellij.libraries.compose.runtime.desktop.jar` and `compose.swing`. The Kotlin plugin ships
  **`kotlinc/lib/compose-compiler-plugin.jar`**. Compiling `@Composable` code at runtime is feasible, but needs our
  own compile step with that plugin. The JSR-223 script engine (`intellij.kotlin.jsr223.jar`) won't apply it by default.
  Jewel jars not located by file name yet (may be packaged inside other module jars). To verify.
- Kotlin scripting jars are bundled in the IDE's Kotlin plugin (`kotlin-scripting-*`, `scripting-compiler`).
  A runtime may be able to reuse them instead of shipping its own compiler. To verify in a spike.

---

## 10. How LivePlugin works under the hood (source read, v0.12.1)

| Step | What LivePlugin does | Where |
|---|---|---|
| Compile | **Bundles its own standalone Kotlin compiler** (`kotlin-compiler-embeddable` 2.4.21 + scripting jars), behind a wrapper in a **separate classloader**. The Kotlin compiler has classes with the same names as IntelliJ's ("expected kotlin.String but was kotlin.String"). It deliberately does **not** use Kotlin script engines ("Kotlin script seems to have few problems"). Output is cached, recompiled only when the source hash changes. **No Compose compiler plugin.** | `kotlin-compiler-wrapper/`, `KotlinPluginRunner.kt` |
| Load | A new `UrlClassLoader` per run. Parents: IDE + plugins named in `// depends-on-plugin <id>`, extra jars via `// add-to-classpath`. The old one is dropped when `pluginDisposable` is disposed. | `PluginDependencies`, `KotlinPluginRunner.kt` |
| Register: public API | actions (`ActionManager`), tool windows (`ToolWindowManager.registerToolWindow`), intentions (`IntentionManager.addAction`/`unregisterIntention`), inspections (added straight into the **current inspection profile**, a workaround rather than the EP) | `actions.kt`, `toolwindows.kt`, `plugin-util.kt`, `implementation/inspections.kt` |
| Register: **Door A** (`@TestOnly` `registerExtension(ext, order, disposable)`) | **status bar widgets** (`StatusBarWidgetFactory.EP_NAME`) and **console filters** | `widgets.kt`, `implementation/console.kt` |
| Register: Door B (`DynamicPlugins`/`PluginInstaller`) | **Not used.** | — |
| Publish | "Package Plugin as Zip": compiled classes + a hand-written `plugin.xml` → a real plugin zip for Marketplace upload. A packaged plugin starts itself via `AppLifecycleListener` / `DynamicPluginListener`. | `CreateKotlinPluginZipAction`, `PackagedPlugin.kt` |
| Remote dev / split mode | No frontend/backend handling found. | — |

**Why it bundles a compiler:** the IDE's Kotlin compiler lives in the **Kotlin plugin, which only IntelliJ IDEA
(and Android Studio) ship.** Checked locally: IntelliJ IDEA 2026.3.1 has `plugins/Kotlin` with
`compose-compiler-plugin.jar`, and **RustRover has no Kotlin plugin at all.** Reusing the IDE's compiler would make a
runtime **IDEA-only**. Bundling one (LivePlugin's choice) works in every JetBrains IDE, at the cost of a compiler/JDK
bump in every release (LivePlugin's last commits are exactly that).

**Precedent:** LivePlugin is on the Marketplace while using Door A (`@TestOnly`). That's evidence the Marketplace
tolerates it, not a guarantee.

---

## 11. Are the needed extension points "dynamic"? (checked in the 2026.3.1 install, 263.8311.30)

A plugin can be loaded or unloaded **without a restart** only if every extension point it uses is declared
`dynamic="true"`. Scanned every jar under `IntelliJ IDEA.app/Contents/{lib,plugins}` for the declarations:

| Capability | Extension point | `dynamic="true"`? | Declared in |
|---|---|---|---|
| Settings pages | `applicationConfigurable`, `projectConfigurable` | ✅ both | `intellij.idea.ultimate.customization.jar`, `frontend-split.jar` |
| Custom editor tabs | `fileEditorProvider` | ✅ | same |
| Gutter icons | `codeInsight.lineMarkerProvider` | ✅ | `intellij.platform.lang.jar` |
| Inlays | `codeInsight.declarativeInlayProvider`, `codeInsight.inlayProvider` | ✅ both | `intellij.platform.lang.jar` |
| Floating editor toolbars | `editorFloatingToolbarProvider` | ✅ | customization / `frontend-split.jar` |
| Search Everywhere entries | `searchEverywhereContributor` | ✅ | `intellij.platform.lang.jar` |
| Project view decorations | `projectViewNodeDecorator` | ✅ | `intellij.platform.lang.impl.jar` |
| Themes | `themeProvider` | ✅ | `intellij.platform.ide.impl.jar` |
| Tool windows / status bar widgets | `toolWindow`, `statusBarWidgetFactory` | ✅ both | `intellij.platform.ide.jar` |

**Consequence:** a generated mini-plugin that uses only these extension points is restart-free as far as the
declarations go. Whether the (internal) loader actually succeeds depends on unload hygiene (leaked references block
unloading), which only a spike can confirm. The same declarations appear in `frontend-split.jar`, so the frontend
(client) process of remote development knows these extension points too.

---

## 12. What every IDE already has vs. what we must ship (IntelliJ IDEA 2026.3.1 vs RustRover, local installs)

| Piece | IntelliJ IDEA | RustRover | Consequence |
|---|---|---|---|
| Kotlin **compiler** (`plugins/Kotlin`) | ✅ | ❌ no Kotlin plugin | Must be **bundled in our plugin zip** to work outside IDEA |
| Kotlin **stdlib** (runtime) | ✅ `lib/util-8.jar` | ✅ `lib/util-8.jar` | Compiled code runs everywhere; don't ship a stdlib |
| Compose **runtime** | ✅ `lib/intellij.libraries.compose.runtime.desktop.jar` | ✅ same | Compose UI runs everywhere |
| **Jewel** | ✅ `plugins/platform-compose-plugin/lib/modules/intellij.platform.jewel.foundation.jar` | ✅ same | Generated plugins declare a module dependency on it |
| Compose **compiler plugin** | ✅ inside `plugins/Kotlin` only | ❌ | Bundle it next to our compiler, same Kotlin version |

**Rule:** the *compiler* is ours (bundled); everything the compiled code *runs against* comes from the IDE. A
`plugin.xml` dependency on `org.jetbrains.kotlin` would make our plugin IDEA/Android Studio-only.

---

## 13. Spike: compile a mini-plugin with our own compiler and load it live (2026-11-26, IU-263.8311.30)

Throwaway plugin `spike.mini`: a settings page (`applicationConfigurable`), a gutter icon on `// SPIKE` comments
(`codeInsight.lineMarkerProvider`, language `kotlin`), and a Compose/Jewel tool window (`toolWindow` +
`addComposeTab`, with a `remember { mutableStateOf }` click counter). Driven from inside the IDE through the
`run_inspection_kts` MCP tool (an inspection script runs in the IDE process). That harness is spike-only and
IDEA-only, not part of the design. The sources, the build script and the logs are kept for reference in
`docs/research/spikes/2026-11-26-mini-plugin-loader/`.

| Step | Result |
|---|---|
| Compile with standalone `kotlin-compiler-embeddable` 2.4.21 + `kotlin-compose-compiler-plugin-embeddable` 2.4.21 (sha1 verified), classpath = IDE `lib/*.jar` + `plugins/platform-compose-plugin/lib/**`, `-no-stdlib -jdk-home <IDE>/jbr` | ✅ **2 s**, `ComposableSingletons…` generated (Compose transform ran). Runs on the IDE's bundled JBR, so **no separate JDK** |
| Descriptor: `<dependencies>` with `<plugin id="com.intellij.modules.platform"/>` + modules `intellij.libraries.compose.{runtime,foundation}.desktop`, `intellij.platform.jewel.{foundation,ui,ideLafBridge}`, `intellij.platform.compose` | ✅ resolved |
| Load via `loadDescriptor(dir, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER)` + `DynamicPlugins.loadPlugin(d)` (both `@Internal`), from a scratch dir, nothing installed | ✅ **~0.5–0.7 s**, no restart |
| Settings page / gutter provider / tool window present after load | ✅ all three; tool window content = `JewelComposePanelWrapper` |
| Unload (`DynamicPlugins.unloadPlugin`) | ✅ **~0.5–0.8 s**, no restart |
| Reload new code in the same session (v2 → v3) | ✅ `version=3` running, **even while the old classloader was still leaked** |

**Finding 1: a live load applies *every* pending plugin change.** `computeNewPluginsState()` uses
`createActualContext()`, i.e., the saved `disabled_plugins.txt`. With DevKit, `com.gafner.azd` and
`com.intellij.platform.daemon` disabled-but-running, the plan also unloaded Node.js, Tailwind, Develocity, DevKit
modules…; Develocity "explicitly requires restart", so the whole load was refused. **Design rule:** before any
live load or unload, check for pending changes (loaded && disabled on disk, pending installs/updates). If there
are any, do not live-load; offer "restart to apply".

**Finding 2: a *visible* tool window leaks the plugin on unload (platform-side).** The IDE's own analyzer
(`AnalyzeClassloaderReferencesGraph` on a heap dump) gave: `SwingDropTarget → EditorsSplitters →
ThreeComponentsSplitter.lastComponent → InternalDecoratorImpl → ToolWindowImpl → stripeTitleProvider →
RegisterToolWindowTaskData.contentFactory = spike.mini.SpikeToolWindowFactory → PluginClassLoader`. The IDE then
shows a "restart advised" notification. The tool window was visible because the IDE **restores it from the saved
layout** on load. **Hiding every contributed tool window before unloading → classloader collected within 10 s.**
**Design rule:** hide our customization's tool windows before unload; then verify collection with a
`WeakReference` + GC; if still referenced, tell the user that a restart frees memory (reload keeps working).

**Finding 3: the update checker nags about live-loaded plugins.** It posted "Cannot update plugin: Unable to
identify where Spike Mini (throwaway) was installed from". Generated plugins need an update-source answer.
*Follow-up (2026-11-27, 263 sources):* the notice is `notification.missing.plugin.update.source.message`, raised by
`PluginsMissingUpdateSourceNotifier` for every loaded non-bundled plugin whose
`PluginUpdateSourceService.getPluginUpdateSourceId(id)` is null. The feature is `@Internal`, behind registry flags
(`platform.enable.plugin.update.source.feature` and two more) and **monolith-only** (`AppMode.isMonolith()`).
There is no "local/none" source type, only Marketplace or `createCustomRepositoryPluginUpdateSourceId(host)`.
Candidate fix: `setPluginUpdateSourceId(pluginId, createCustomRepositoryPluginUpdateSourceId(<our own host>))`
after each load. Not verified yet.

**Noise seen, not ours:** UI freezes of 45 s and 33 s attributed by the IDE to Writerside
(`VfsUtilCore.visitChildrenRecursively`) right after restart; `ClassNotFoundException` for Docker's
`ComposeFilesSynchronizedWithServiceView` during state save.

---

## 14. Can the Claude Code plugin install the IDE plugin? (2026-11-27, read-only research)

Five research threads read the 263 sources, the installed 263.8311.100 jars, the Claude Code 2.1.332 binary and
the official docs. **Nothing was run against an IDE.** One thread (Claude Code plugin capabilities) was re-checked
by a second agent: 17 claims confirmed, 6 confirmed with a caveat, none refuted. The other four re-checks did not
run (usage limit), so the facts marked ✔ below were re-checked by hand against the same primary sources. Full
per-thread results: `docs/research/2026-11-27-install-research/*.md`.

**The Claude Code side**

| Fact | Status |
|---|---|
| A Claude Code plugin has **no install, update or uninstall hook**. `claude plugin install` cannot bring anything along | ✔ re-checked by the second agent |
| A plugin can ship a skill or command that has Claude run a script from the plugin. The user gets the normal Bash permission prompt (it shows the command line, not what the script does) | ✔ |
| A `SessionStart` hook, a mod or a bundled MCP server runs unprompted with full user rights. Usable for a one-line hint, wrong for installing | ✔ |
| `claude plugin install <name>@<marketplace>` run by an outside program shows **no Claude-side prompt** for an ordinary plugin | ✔ |
| A plugin from a local-directory marketplace is loaded **in place** (no copy), so the directory must stay at a stable path. Rewriting it is the update. A running session needs `/reload-plugins` | ✔ |
| Do not put the 60–70 MB zip inside the Claude plugin: marketplace clones time out at 120 s, Git LFS content never arrives, each version is cached again | ✔ |

**Prior art: every tool that does this copies files and asks for a restart**

| Tool | What it does |
|---|---|
| Claude Code CLI up to 2.0.58 (Dec 2025) | Copied its vendored JetBrains plugin into `<config>/plugins` on every start in a JetBrains terminal, **without asking**, then "Restart <IDE>". Guessed the directory by product-name prefix and got it wrong for many users (issue 3562) |
| Claude Code CLI today (2.1.332) | Installs nothing for JetBrains: detects the folder and says "install it from the JetBrains Marketplace, then restart". Since 2.1.318 it no longer installs even the VS Code extension at startup |
| JetBrains Junie CLI | Finds running IDEs from the process list, asks "Should we install it?", downloads the build-matched zip from Marketplace, unzips into the plugins directory, asks for a restart |
| Amazon Q CLI | Writes an embedded jar into `<config>/plugins/<name>/lib/` |
| Gemini CLI | No JetBrains installer; tells the user to install by hand |

**Ways to get a plugin into the IDE from outside**

| Way | Works while the IDE runs? | Restart? | Needs | Verdict |
|---|---|---|---|---|
| **Unzip into the user plugins directory** | Files can be placed; nothing loads | Yes, always | The exact directory | Works for any plugin today. First install only |
| **`jetbrains://<tool>/plugin/install?id=<id>`** given to the launcher (new in 263, `InstallPluginJbProtocolCommand`, internal) ✔ | Yes | No, if the plugin can load live | The IDE must find the id: Marketplace, or a custom repository **it already knows** | Best experience, but only once the plugin is published or the repository is registered |
| **`GET /api/installPlugin?action=install&pluginId=<id>`** on the IDE's built-in web server ✔ | Yes | Same | Same, plus a localhost `Origin` header (without it the IDE asks "Do you trust unknown host?") | Same flow as the URL; the "Install to IDE" button on Marketplace uses it |
| `<launcher> installPlugins <id> <repo-url>` ✔ | **No**: a running IDE answers "Only one instance … can be run at a time", exit 1 | Not applicable | IDE closed; ids and repository URLs only (no zip path; a `file://` index should work, untested) | No advantage over placing files while the IDE is closed |
| Settings → Plugins → Install Plugin from Disk (opened from outside with `jetbrains://<tool>/settings?name=Plugins`) | Yes | No on first install if the plugin can load live; **always** when replacing an installed version ✔ | 3–4 user clicks | The manual fallback |
| `<launcher> ideScript <file>`, MCP `run_inspection_kts` | Yes | No | Runs arbitrary code in the IDE with no prompt | **Rejected.** Silent code execution; JetBrains gates the equivalent `run_ide_script` behind a registry key, Brave Mode and per-script approval |
| `<launcher> exit --restart` | Yes | It is the restart | — | **Rejected** as automation: restarts without asking and kills sessions the IDE hosts |

Both by-id routes show the IDE's own "Choose Plugins to Install or Enable" dialog; that dialog is the consent step.
Where the IDE learns a custom repository: Settings → Plugins → Manage Plugin Repositories; the `idea.plugin.hosts`
property (restart); an installed plugin's `com.intellij.updateSettingsProvider` extension (dynamic ✔); an
experimental `plugins: repositories:` entry in a trusted project's `intellij.yaml`. Editing `updates.xml` from
outside while the IDE runs is not picked up.

**Facts the file route rests on**

| Fact | Status |
|---|---|
| Every running 263 IDE writes `<JetBrains data dir>/discovery/<pid>-ide-instance.json` with `paths.plugins`, `paths.installDir`, `paths.config`, `ideInfo.buildNumber`, `properties.mcpServerUrl`, `pid` | ✔ file present on this machine |
| Default plugins directory: macOS `~/Library/Application Support/JetBrains/<name>/plugins`, Windows `%APPDATA%\JetBrains\<name>\plugins`, Linux `~/.local/share/JetBrains/<name>` (**no** `plugins` subfolder). `<name>` is `dataDirectoryName` in `product-info.json`. `idea.plugins.path` overrides it | from sources; Linux and Windows not tested |
| The directory is read only at startup. Nothing watches it | ✔ (`DynamicPluginVfsListener` needs `-Didea.auto.reload.plugins`) |
| Only archives directly in `<plugin>/lib` (plus declared modules in `lib/modules`) are loaded. A sibling folder such as `compiler/` is ignored; the bundled Kotlin plugin does the same with `kotlinc/lib` (57 jars) | ✔ |
| A `.zip` left in the plugins directory is ignored; it must be unpacked | loader probe by the research agent |
| A plugin that simply appears on disk gets **no third-party consent dialog and no signature check**. Consent is replayed only for ids in `<config>/alien_plugins.txt` | ✔ so the Claude side is the only place to ask |
| Replacing the files of a **loaded** plugin from outside is unsafe: jars are memory-mapped and opened lazily; unpacking over the old folder leaves stale jars on the classpath | from sources and a loader probe |
| `<config>/.lock` holds the pid of a running IDE | ✔ per research agent |

**Can our own plugin load without restart when the IDE installs it?** Yes by the declarations: `mcpServer.mcpToolset`,
`toolWindow`, `errorHandler` and `platform.rpc.backend.remoteApiProvider` are all `dynamic="true"` ✔, content
modules do not block it, and the MCP server announces a changed tool list. What forces a restart: `require-restart="true"`
(the AZD and JirAI plugins on this machine set it ✔), components, a non-dynamic extension point, a pending
restart in the IDE, or installing over an existing version. Not tested with a real build.

**Also learned:** the IDE's MCP server is **off by default** (`enableMcpServer=false`); the MCP Server plugin shows
its own banner offering to connect Claude. Remote development has `remote-dev-server installPlugins` (backend) and
`installFrontendPlugins` (client, installs into `<plugins>/frontend`); how a non-Marketplace split plugin reaches the
client is open.

---

## 15. How skills reach Claude Code from the IDE (2026-11-27)

| Channel | Reaches | Usable by our plugin today? |
|---|---|---|
| A Claude Code plugin, installed at user scope | Every Claude Code session, including ones the IDE starts | **Yes.** This is the design |
| `com.intellij.mcpServer.bundledSkillsProvider` (experimental API in a public module of the MCP Server plugin ✔) | Only sessions started by the bundled Air plugin, which passes a generated folder with `--add-dir` (this session was started that way) | **No.** Air is the only reader, and it checks each skill id against a built-in table (`BundledSkillStates` ✔, about 20 ids); unknown ids are treated as "unbundled" and blocked. A `claude` typed in a terminal gets nothing. Not tested with a stub provider |
| A personal skill written to `~/.claude/skills/<name>/` | Every session | Possible, but it writes into the user's Claude configuration, has no namespace, and brings no commands or versioning |
| Skills served by an MCP server (Claude Code 2.1.331+, public beta) | Every session connected to that server | Not through the IDE's built-in MCP server; it does not implement the extension |

Re-check the second and fourth rows on each new IDE and Claude Code release; either could become the better channel.

---

## 16. What the "connect" prompt of other Claude Code plugins is, and what our plugin could show (2026-11-27)

Read from the official docs pages saved during the §14 research (`mcp.md`, `plugins/mods/*.md`) and from the
plugin files installed on this machine. **Nothing here was run.**

**What the prompt is.** The installed Atlassian plugin's `.mcp.json` lists one remote server,
`https://mcp.atlassian.com/v2/mcp`; the GitHub plugin lists `https://api.githubcopilot.com/mcp/` with an
`Authorization` header. Claude Code starts a plugin's servers itself when the plugin is enabled. When a remote
server answers `401` or `403`, Claude Code flags it in `/mcp`, shows a startup notice, and runs the OAuth sign-in.
So the prompt belongs to Claude Code, its only action is sign-in, and the plugin runs no code there. It cannot
run an installer, and before the IDE plugin exists nothing on the IDE side could answer.

**What a plugin can do that gives the same experience**

| Mechanism | What the user sees | Notes |
|---|---|---|
| **Mod** (code in the plugin that runs inside Claude Code; on by default since 2.1.287, this machine has 2.1.332) | A band above the prompt or a pane, with buttons; a status line; a toast; a question (`$.ui.ask`); a `/command` that runs with no Claude turn | It can also read files (`$.fs`), run programs (`$.process.run`, 30 s default, 10 min at most), make HTTP requests (`$.http.fetch`, 30 s and 4 MiB per call), register tools for Claude (`mcp__<plugin>__<name>`), and connect an MCP server the plugin's manifest lists (`$.mcp.connect`). Runs in terminal sessions, including a JetBrains terminal, the Desktop app's Code tab and the VS Code extension. In `claude -p` and the Agent SDK its hooks run but nothing is drawn. Not sandboxed; an organization can switch mods off |
| **Dialog from the plugin's own MCP server** ("elicitation") | An interactive dialog in the terminal, form fields or "open this link?" | Only mid-task, so Claude has to call one of the server's tools first. Needs a server process in the plugin, and something on the machine to run it. Stdio plugin servers get both modes from 2.1.287 |
| Plugin options (`userConfig`) | A value prompt when the plugin is enabled in `/plugin` | Asks for a value; starts nothing |
| Skill plus script (§14) | The normal Bash permission prompt | Works everywhere; the plainest |

**What this opens up for "connect".** The discovery file of a running IDE (§14) lists its MCP server address and
its open projects. A mod can read it, pick the IDE that has the session's project open, and either connect an MCP
server entry of the plugin or register our tools itself and forward the calls over local HTTP. Either way the
user would not have to wire the IDE's MCP server into Claude Code by hand, which the current design assumes, and
that server is off by default.

---

## 17. Spike: a mod as the connector (2026-11-27, Claude Code 2.1.332)

Throwaway mod `aintellij-spike` (a manifest, a hooks file of about 200 lines and a small type file), loaded into a
live session that the IDE itself had started. It talked to a stand-in "IDE" server (a Python script in the scratch
folder) that behaves like the planned endpoint: a token header on every request, requests with an `Origin` header
refused, and a slow job that is waited for in short requests. Nothing was installed anywhere. Both were removed
after the test. The sources are kept for reference in `docs/research/spikes/2026-11-27-mod-connector/`.

| Step | Result |
|---|---|
| `claude plugin validate` | ✅ Passes. It prints every event the mod handles and every call it makes (`fs.read`, `http.fetch`, `process.run`, …) and the hosts it declares. That list is what a user can read before trusting the mod |
| A row above the prompt with a button | ✅ Appeared. The user first saw nothing, then saw it; the cause was not pinned down |
| Button → question (`$.ui.ask`) → run a program (`$.process.run`) → state change → notice | ✅ Three times (server log: 14:27:20, 14:27:42, 14:29:19). The notice read "Connected to IntelliJ IDEA 2026.3.1 RC" |
| Time limit of a button press | ⚠ Once: "ui.press hook skipped: ran past its 10s budget". **A press has 10 seconds.** Waiting for the user's answer or doing long work inside it is wrong; a press should only start work |
| Reading the running IDE's own discovery file, outside the project (`$.fs.list`, `$.fs.read`) | ✅ "IntelliJ IDEA 2026.3.1 RC" |
| Tools the mod registers, called by Claude as `mcp__<plugin>__<name>` | ✅ Three tools. One marked to be offered upfront arrived by itself; the other two loaded through tool search |
| Forwarding a call to the local server with a token header, over a port | ✅ |
| The same over a private socket file (`socketPath`) | ✅ The path has to be short (about 104 characters on macOS) |
| A call that takes 40 s, then 70 s | ✅ As two and three requests of at most 25 s. The 30-second limit is per request, and time spent inside requests does not count against the mod's own 10 seconds |
| The user interrupts during a call | ⚠ The request in flight is cut ("failed: interrupt") while the job on the server goes on. **Long work must be something a later call can pick up** |
| A background check every 20 s (`$.clock.every`) | ✅ |
| In a session the IDE started (JetBrains Air) | ✅ The whole test ran in one |
| Headless (`claude -p --plugin-dir …`, a small model) | ✅ Both tools answered; nothing is drawn there |

Not tested: the Desktop app and the VS Code extension; Windows and Linux; an organization that switches mods off;
the real installer; several sessions with the mod open at the same time.

Side note: the nested `claude -p` run printed a warning that this machine's Claude Code sign-in ends between
2026-12-03 and 2026-12-06.

---

## 18. Step 0b proofs: the real mods API (2026-11-28, Claude Code 2.1.332)

Throwaway mods in the session scratch folder only (`monet-spike`, the §17 spike renamed; `monet-probe`, live runtime
probes; `monet-caller`, a second plugin; `monet-kitprobe`, kit tests). Each loaded for one session with
`claude --plugin-dir <dir> --strict-mcp-config`, started from the repo folder in a pseudo-terminal and stopped by
its own process id. No settings file changed (`~/.claude/settings.json` checksum equal before and after), nothing
installed, nothing enabled. The generated types are committed in `claude-plugin/.claude-plugin/types/` (`VERSION`
= `2.1.332`); line numbers below are in its `claude-code/index.d.ts`. The `claude-code-mcp` entry is empty on
purpose (`--strict-mcp-config`: no MCP server of this machine is named in the repo).

### 18.1 Mods run on this machine

`claude plugin test <scratch mod>` with one kit test: `(pass) one passing test … 1 pass 0 fail`, and no line
`hooks modules are turned off`. In the interactive `--plugin-dir` session the spike's row above the prompt was drawn
("AIntelliJ test · the stand-in server is not running [ Retry ]"). **Mods are on.**

### 18.2 The generated types

The engine wrote `.claude-plugin/types/` at the first load: `claude-code/index.d.ts` (23,553 lines, first line
`// Written by Claude Code 2.1.332.`), `claude-code-tools/index.d.ts`, `claude-code-mcp/index.d.ts`, a
`tsconfig.json` (`typeRoots ["."]`, `types ["claude-code","claude-code-tools","claude-code-mcp"]`, `include
["../../hooks","../../types","../../tests"]`) and a `.gitignore` holding `*` (not committed: the folder is
committed on purpose). It also wrote a mod-level `tsconfig.json` (`{"extends":
"./.claude-plugin/types/tsconfig.json"}`). The same API is in the plugin-authoring skill's bundled
`types/claude-code.d.ts`.

Only `claude-code/index.d.ts` is stable for a Claude Code version. The generated `claude-code-tools/index.d.ts`
varies with the account and the build (it lists the tools registered on this machine), and `claude-code-mcp`
with the MCP servers connected. The `VERSION` file says the same.

### 18.3 `$.tool.register`

`register: (tool: ToolSpec) => Promise<OpValueOf['tool.register']>` (l. 4055), result `{ tool: string }`, the full
name `mcp__<plugin>__<name>`. `ToolSpec` (l. 19463): `name` ("letters, digits, `_`, `-`; up to 64"),
`description`, `inputSchema?: Record<string, unknown>` (default `{ type: "object" }`), `isDeferred?: ToolDeferral`
where `type ToolDeferral = boolean` — "`false` puts its schema in the prompt's tool list, `true` behind ToolSearch.
Left out, … behind ToolSearch". "Rejects until the session binds, at `session.start`"; "A name registered again is
replaced". Live: `{"tool":"mcp__monet-probe__probe_echo"}`.

### 18.4 The event filter: a RegExp is accepted for `tool`

`Matcher` (l. 7919–7935): "A leaf is `===` or a RegExp (`{ command: /^p4 / }`); an array is any-of; an object is a
partial of an OBJECT". A string is never a glob (`mcp__x__*` would match only that literal name). Proved three ways:
`claude plugin validate` lists `tool.run{tool=/"^mcp__monet-probe__"/}`; a kit test's `$.tool.call` reached the
regex hook; live, a **second** plugin's `$.tool.call({ tool: 'mcp__monet-probe__probe_echo', … })` answered
`{"result":"echo: from-caller"}` and a model turn's call answered `echo: hi` ("Allowed by auto mode"). A plugin's
own `$.tool.call` of its own tool skips its own hooks ("The hooks of the calling plugin are skipped here as on every
op") and fails with "registered the tool probe_echo but no hook answered this call". The array form works for the
guard: `{ tool: ['Read', 'Write', 'Edit', 'NotebookEdit', 'Grep', 'Glob'] }` type-checks and denied all of them
in a kit test.

`.catch` (`Registration`, l. 12974; `CatchHandler`, l. 1682): one per registration, the handler is `($, e, next)`
with `next.called` and `next.error`; the documented guard form is
`.catch(($, e, next) => next.called ? next(e) : { deny: 'why' })`. Budget `HookBudget.ms` 10 s of the hook's own
time, `catchMs` 1 s; for a `tool.call`/`tool.run` hook "on a tool its own plugin registered" there is no budget ("it
is that tool's body").

### 18.5 `tool.call` / `tool.run` deny result

`ToolCallResult` (l. 18660) is `{ deny: string }` | `{ result, context?, ref?, text?, isReadOnly? }` |
`{ isError: true, result, text?, … }`. `deny`: "Refuses the call: the model receives the text as an error result.
… Returned after the tool answered without error it withholds that result and undoes nothing". Kit: a `tool.call`
guard's deny reached the caller as `{"deny":"private folder"}`; a `tool.run` hook that threw, through its `.catch`
deny, reached the engine caller as `{"isError":true,"text":"kitprobe failed: no implementation for fs.read"}`.

### 18.6 `$.http.fetch`

`fetch: (url: string, init?: HttpInit) => Promise<HttpResponse>` (l. 4612). `HttpInit`: `method?`,
`headers?: Record<string, string>`, `body?`, `auth?`, `socketPath?`, `compress?`. `HttpResponse`: `status: number`,
`ok: boolean`, `headers: Record<string, string>` — "Response headers, **lower-cased names**", `text: string`. No
timeout option (Claude Code's own cap is 30 s per request, §17). Live against a local server that sent
`X-Monet-Signature: AbC123`, `X-Monet-Nonce`, `X-Mixed-Case-Header`:

```
"headers": {"content-length":"11","content-type":"application/json","date":"…","server":"BaseHTTP Python/3.15.2",
            "x-mixed-case-header":"v","x-monet-nonce":"n0nce","x-monet-signature":"AbC123"}
```

What the server received: `X-Monet-Nonce` and `x-monet-time` spelled as the mod wrote them, plus
`Connection: keep-alive`, `User-Agent: Bun/1.4.6`, `Accept: */*`, `Host: 127.0.0.1:<port>`,
`Accept-Encoding: gzip, deflate, br, zstd`, `Content-Length`. **No `Origin` and no `Sec-Fetch-*`**, and `Host` is
exactly `127.0.0.1:<port>`, so the endpoint's rules (spec §7.2) let the connector through.

### 18.7 `$.fs.read / list / stat / exists`

- `read: FsReadCall` (l. 4339): the text (or `{ base64 }` with `{ as: 'bytes' }`, ranges with `offset`/`length`);
  rejects when missing or over 4 MiB.
- `list: (path?: string) => Promise<FsEntry[]>` (l. 4360). `FsEntry` (l. 6921): `name`, `kind: 'file' | 'dir' |
  'other'`, `size`, `mtimeMs`, **`isLink: boolean`** ("A symbolic link is `other` with `isLink`"; links not
  followed).
- `exists: (path: string) => Promise<boolean>` (l. 4365).
- `stat: (path: string, options?: FsStatOptions) => Promise<FsStat>` (l. 4421). **Real path: yes.** `{ resolve: true }`
  adds `realPath?: string` — "absolute, every symbolic link followed, `.` and `..` folded"; absent when the path
  leads nowhere or a hook withheld it; "a hard link, a volume or file-id spelling (macOS `/.vol/`) or a case alias
  keeps its own spelling". Rejects "` failed: ENOENT` last for a missing path". Live: `stat('/tmp', { resolve:
  true })` → `{"kind":"dir","isLink":true,"realPath":"/private/tmp",…}`. The type's own example is a Read guard
  allow-listing on `realPath`, and for a Write to a file not there yet it resolves the parent folder.
- Also `write: (path, text) => Promise<void>` (creates folders).

### 18.8 `$.process.run`

`run: (argv: readonly string[], init?: ProcessRunInit) => Promise<ProcessRunResult>` (l. 4637). `ProcessRunInit`:
`cwd?`, `env?`, `stdin?`, **`timeoutMs?`** ("30 seconds when absent, ten minutes at most"). Result `{ exitCode,
stdout, stderr, isStdoutTruncated, isStderrTruncated }` (4 MiB per stream). "CLI only". The OS needs no program:
`$.session.machine()` (l. 3757) answers `sysname` as `uname -s` prints it, and `$.session.info()` a `platform`.

### 18.9 `$.clock`, `$.env`

`now: () => Promise<number>` (l. 4534, ms since the epoch); `sleep: (ms: number, options?: SleepOptions) =>
Promise<void>` (l. 4548, `{ signal?: AbortSignal }`; the sleep counts against the hook's budget); also `after`,
`every`. `$.env.get: (name: string) => Promise<string | undefined>` (l. 4757); "`name` must be a string literal".
Live: `HOME` → the user's home folder.

### 18.10 `$.session.version`, `$.session.cwd`, a session id

- `version: () => Promise<SessionVersion>` (l. 3715): `{ version: string; base?: string; builtAt?: string }`. Live:
  `{"version":"2.1.332","base":"2.1.332","builtAt":"2026-11-24T19:09:44Z"}`.
- `cwd: () => Promise<string>` (l. 3623), absolute; `root()` is the project root. Live: the repo folder.
- **A session id exists:** `id: () => Promise<string>` (l. 3644), "the session's id (the transcript file's name)".
  Live: a UUID (`<uuid>`). `$.process.hookEnv()` also carries
  `CLAUDE_CODE_SESSION_ID`. So `X-Monet-Session` is `await $.session.id()`; no random id is needed. (Randomness, if
  wanted, is `crypto.getRandomValues` / `crypto.randomUUID`; there is no `io.random` in the API.)

### 18.11 `$.command.register` and `$.command.run`

`register: (command: CommandSpec) => Promise<{ command: string }>` (l. 4098). `CommandSpec` (l. 2454): `name`,
`description`, `argumentHint?`, `immediate?: true`, `aliases?`, `isHidden?: true`, `isTerminalOnly?: true`,
`isWorkspaceFree?: true`; "a built-in's name is refused". Served by `on('command.run', { command }, …)` returning
`{ text }`. `$.command.run` (l. 4082) "Runs a slash command as if the person typed `/command args` … queued and run
once the session is idle", rejecting "inside a hook the turn or the session's start waits on".

### 18.12 The path field of each file tool (`claude-code-tools`)

`Read.file_path`, `Write.file_path`, `Edit.file_path`, `NotebookEdit.notebook_path` — all "The absolute path …".
**Grep and Glob are absent from this machine's tool table** (`claude-code-tools` lists the tools this build
registers here; the reference says to compare them through `String(e.tool)`, and `claude-code/index.d.ts` l. 19153
still names "Glob and Grep among" the tools scripts call). `path` is the field in the tool's public schema,
unconfirmed here. A kit test with `{ tool: 'Grep', pattern, path }` reached the guard and was denied, so a guard
reading `path` for Grep/Glob works where they exist and costs nothing where they do not.

### 18.13 The kit's stubs

Under `claude plugin test` nothing answers `$` by itself: "beneath them the bottom hook throws, naming its event"
(seen: "no implementation for fs.read"). The test's own `on` stands for the engine, and a call on `$` is answered
`{ value }` (or refused `{ deny }`, `ValueOrDeny`). Event names and argument shapes (`EventCalls`, l. 9420–9530):
`fs.read { path, as, offset?, length? }`, `fs.list { path }`, `fs.stat { path, resolve }`, `fs.exists { path }`,
`http.fetch { url, init? }`, `process.run { argv, init? }`, `tool.register` (the `ToolSpec`), `session.start` (answered
`{ cwd }`, not `{ value }`). Proved in a kit test:

```ts
on('fs.read', (_, e) => ({ value: '{"port":1}' }))
on('fs.stat', (_, e) => ({ value: { kind: 'file', size: 1, mtimeMs: 0, isLink: false, realPath: e.resolve ? '/real/run.json' : undefined } }))
on('http.fetch', (_, e) => ({ value: { status: 200, ok: true, headers: { 'x-monet-signature': 'sig' }, text: '{}' } }))
on('process.run', (_, e) => ({ value: { exitCode: 0, stdout: 'hi\n', stderr: '', isStdoutTruncated: false, isStderrTruncated: false } }))
on('tool.register', (_, e) => ({ value: { tool: `mcp__monet-kitprobe__${e.name}` } }))
```

The `http.fetch` stub saw the request headers as the mod spelled them (`{"X-Monet-Nonce":"n"}`), and
`process.run` saw `timeoutMs`. `mock` offers only `clock`, `store`, `env` and `session`; there is no `mock.fs`,
`mock.http` or `mock.process`.

### 18.14 What `$.session.authorize` does

Not a folder grant. `authorize: () => Promise<SessionAuthorization>` (l. 3827), `{ handle: string; kind: 'bearer'
| 'api-key' } | null`: "Holds the session's Anthropic credential on the host and answers an opaque handle", spent
through `$.http.fetch(url, { auth: handle })` "only for a first-party host". Monet has no use for it.

### 18.15 Runtime question (a): sibling imports — yes

`register.tsx` with `import { hex, x } from './lib/x.ts'` loaded live (`"siblingImport": "sibling-import-ok"`) and
under the kit. The API header says so too: "The module, and every file it imports from the plugin, is named .ts,
.tsx, …". One wrinkle: `claude plugin validate` prints a non-failing warning `TS5097: An import path can only end
with a '.ts' extension when 'allowImportingTsExtensions' is enabled` (its type check ignores the mod's own
`tsconfig.json`); the connector's own `tsc` config sets `allowImportingTsExtensions`.

### 18.16 Runtime question (b): adding `~/.monet` to the session — yes, through `/add-dir`, with the person's answer

`$.session.authorize` cannot (18.14). `$.command.run({ command: 'add-dir', args: <absolute dir> })` can:

- It shows "› Prompt from the monet-probe plugin ❯ /add-dir <dir>", then the built-in's two questions: "This session
  hasn't worked here before. Is this a directory you created or one you trust? … Your answer holds for this
  session." (**No, leave it out** preselected / Yes, add it), then "Add directory to workspace" (**1. Yes, for this
  session** preselected / 2. Yes, and remember this directory / 3. No).
- Answered "Yes, add it" + "Yes, for this session": "Added <dir> as a working directory for this session";
  `classic.DirectoryAdded` fired with `"source":"slash_command"` and the directory; no settings file changed.
- `$.command.run` resolves `{}` whether the person adds or declines (declined: 33 s later, `{}`), so success is
  read from `classic.DirectoryAdded`, not from the result.
- **From a `tool.run` hook it rejects at once:** "command.run: called from a tool.run hook, it would wait on the
  turn this hook is holding; run it from a later event (turn.complete) (host check)". From `turn.complete` (after
  `next(e)`, not awaited) it works: the questions appear when the turn ends. From `session.start` it must be
  deferred too (here `$.clock.after(3000, …)`).
- The mod cannot stop the person from picking "Yes, and remember this directory", which writes their settings.
- After the add, `$.tool.check` for Read in the folder said `allow`; for Write it still said `ask` in auto mode, the
  same as a Write in the session's own folder.

### 18.17 Runtime: HMAC-SHA256 — `crypto.subtle` has only `digest`

The global types declare `crypto.subtle` with `digest` alone (l. 21923: `readonly subtle: { digest(algorithm, data):
Promise<ArrayBuffer> }`, plus `randomUUID`, `getRandomValues`). Live: `Object` keys of `crypto.subtle` → `["digest"]`;
`subtle.importKey` → `TypeError: subtle.importKey is not a function`. **`crypto.subtle` HMAC does not work.**
HMAC-SHA256 built by hand on `crypto.subtle.digest('SHA-256', …)` (RFC 2104: 64-byte block, `0x36`/`0x5c` pads)
gives the right answer: key `000102…1f` (32 bytes), message
`monet-req-v1\nPOST\n/tool/echo\nn0nce\n1700000000\nabc` → `4a75039a41dda5e3a38b617c7d5f5d29966a9f6a26f175256eed013c1fd35cc9`,
equal to `openssl dgst -sha256 -mac HMAC -macopt hexkey:000102…1f`. `sha256("abc")` → `ba7816bf…15ad` (correct).

### 18.18 Fallbacks taken

- **Sibling imports: yes** → no `bundleConnector` step; `hooks/lib/*.ts` ship as files and `register.tsx` imports
  them with `.ts` extensions.
- **Add-dir: yes, by `$.command.run({ command: 'add-dir', args })` with the person answering the built-in's
  questions** (started after the turn, from `turn.complete`; confirmed by `classic.DirectoryAdded`) → Task 21 does
  that instead of only printing the text; it still prints "type `/add-dir ~/.monet`" where the command cannot run
  (it rejects, nothing is drawn, `claude -p`) or the person declined.

### 18.19 Closed-RustRover file install (2026-11-28, RustRover 2026.3.1.1, build 263.7307.349)

Jonathan approved this proof at 10:02 and closed RustRover at 10:04. Expected: Monet loads, and nothing else changes.

- **Before.** No RustRover process (`pgrep -f RustRover.app` found nothing). Target: the **user** plugins folder
  `~/Library/Application Support/JetBrains/RustRover2026.3/plugins`, which had no Monet. The bundled
  `RustRover.app/Contents/plugins` was not touched. There was no RustRover discovery file: the IDE removes its own
  at exit, so the folder came from the product's `dataDirectoryName`. Its listing was saved.
- **Install.** The Task 3 zip `build/distributions/Monet-1.0.0-SNAPSHOT.zip` (built 10:02) was unzipped into a
  sibling `plugins.monet-staging/`. `Monet/` (with `claude-plugin/`, `compiler/`, `lib/` holding
  `Monet-1.0.0-SNAPSHOT.jar` and `modules/`) was renamed into `plugins/`, and the empty staging folder was removed.
- **Start.** `open -a RustRover.app`. Only the new part of `~/Library/Logs/JetBrains/RustRover2026.3/idea.log`
  was read:

  ```
  2026-11-28 10:04:59,520 [ 343] INFO - #c.i.p.i.b.AppStarter - Loaded custom plugins: … Monet (com.gafner.monet, 1.0.0-SNAPSHOT), …
  ```

  No line of that startup names Monet or `com.gafner.monet` except this one, and there is no ERROR or SEVERE line.
  The "Problems found while loading plugins" block lists only other plugins (Big Data Tools Core UI, JSP, Bean
  Validation, AI Assistant Experimental, DevKit, Spring Debugger), plus 30 "excluded from candidate set" lines for
  other plugins that need another build. Nothing mentions Compose modules or a missing dependency of ours. The UI
  was not touched.
- **Quit.** `osascript -e 'quit app "RustRover"'` printed `User canceled. (-128)`, but the IDE shut down cleanly
  anyway: the log ends with `IDE SHUTDOWN` at 10:06:36, and no RustRover process remained.
- **Remove.** `plugins/Monet` was renamed out to `plugins.monet-staging/`, deleted there, and the staging folder
  was removed. The plugins folder listing is identical to the one taken before, apart from the folder's own mtime.
  `disabled_plugins.txt` is unchanged, with no Monet line, and no file under `options/` mentions `monet`.
- **Result: as expected.** Monet loads from a plain folder copy into a closed IDE's plugins folder, and removing the
  folder restores the prior state. Settings → Plugins was not opened (no UI clicks); the "Loaded custom plugins"
  line stands for it.

### 18.20 Live replace of an installed customization (2026-11-28, light tests on IU 263.8311.100)

Spec §11's first proof, kept in the repo as `src/test/kotlin/com/gafner/monet/gateway/GatewayInstallTest.kt` (through
`Platform263Gateway`). Each jar is built in the test: `META-INF/plugin.xml` with
`<plugin id="com.intellij.modules.platform"/>`, a `notificationGroup` extension, and a Java class `t.V` whose
`v()` returns the version. **v1, v2 and v3 have the same file name** `monet-037dbee7e64e.jar` and go into the test
sandbox's plugins folder (`.intellijPlatform/sandbox/Monet/IU-2026.3.1/plugins-test`, checked by `SandboxGuardTest`).
Command: `./gradlew :test --no-scan --tests '*GatewayInstallTest*'` → 10 tests, 0 failures.

- **Replace an installed version live: yes** (`testReplacesInstalledVersionLive`). Install v1 → `v()` = "1".
  `PluginInstaller.uninstallDynamicPlugin` returns true, the jar is gone, the plugin is no longer loaded. Install v2
  (same file name) → loaded, `v()` = "2", a different class loader, descriptor version "2". Uninstall again, install
  v3 → `v()` = "3". The log shows the platform takes the plugin out of its plugin set on
  each unload ("Following plugins will be removed from context completely: … (com.gafner.monet.c.037dbee7e64e, 1)").
  In the log, v1 load → v1 unload → v2 load is about 0.3 s in all (timestamps 4899, 5032–5053, 5202 ms).
- **Replace while a v1 class is still held: yes** (`testReplacesWhileOldClassloaderIsHeld`). The test keeps
  `Class t.V` of v1, uninstalls, installs v2: the new loader answers "2" and the held v1 class still answers "1".
  Same result as the §13 spike, now for an installed jar of the same name.
- **Installing while the old version is loaded** is refused by the gateway itself, without calling the platform
  (the platform's `installAndLoadDynamicPlugin` copies the new jar over the open one before it notices the old
  version is loaded). The installed jar's bytes stay unchanged and v1 keeps running. The same holds when the loaded
  version has been disabled on disk.
- **Disabled id (installed before, then disabled):** the gateway only copies the jar into the plugins folder; nothing
  loads and the id stays disabled.
- **`testFreshDisabledIdBehaviourIsPinned` (id never installed, disabled first, the platform call directly): not what
  the plan expected.** 263.8311.100 returns **false** (restart), loads **nothing**, leaves the jar in the plugins
  folder, and still **drops the disabled flag**. The log: "new plugins state did not meet expectations: … was
  expected to be loaded but was excluded: … is marked disabled", then "Marking plugins 'enabled': [….615b7767eb16]
  (applied)". `PluginInstaller` (behind `plugins.drop-disabled-flag-of-uninstalled-plugins`, default true) calls
  `DynamicPlugins.loadPlugin` with the actual context, which still has the id disabled, and enables it whatever the
  result. That is why the gateway never hands a disabled id to the platform.
- **New finding: uninstalling a loaded plugin that is disabled on disk leaves a stale descriptor.**
  `uninstallDynamicPlugin` unloads it and deletes the jar (returns true), but the unload removes a plugin from the
  plugin set only when it is not disabled, so `PluginManagerCore.getPlugin(id)` still returns the old descriptor.
  Once the id is enabled again, a fresh install of the same id sits beside that stale descriptor, and the next unload
  fails with "was expected not to be loaded but was included in the module graph" (restart needed). Seen first as
  test pollution across tests. The gateway now enables such an id for the uninstall and disables it again
  afterwards; `testInstallWhileOldLoadedRefusesWithoutTouchingTheJar` asserts no descriptor remains. The test
  `tearDown` re-enables test ids before uninstalling. Still open (Task 14): a customization that the IDE found
  disabled **at startup** is in the plugin set but not loaded; its uninstall only deletes the jar, and the same
  stale-descriptor collision would follow an enable plus install in that session.
- **Reasons the IDE gives** (`DynamicPlugins.validateCanLoadWithoutRestart`): for components, "… cannot be dynamically
  loaded/unloaded because it declares components: …". For a non-dynamic extension point: the first extension point
  without `dynamic="true"` in the 2026.3.1 `lib/` jar descriptors is `com.intellij.projectIndexesWarmupSupport`
  (`lib/intellij.idea.ultimate.customization.jar`, `META-INF/plugin.xml`), and the reason is "plugin 'Customization:
  test gateway-reasons' (com.gafner.monet.c.d06bb7cb0f35, 1) cannot be loaded/unloaded dynamically because it uses
  non-dynamic extension point 'com.intellij.projectIndexesWarmupSupport' from module intellij.platform.warmup."
- The startup script that `PluginInstaller.installAfterRestart` writes is still `action.script` in
  `PathManager.getStartupScriptDir()` (`StartupActionScriptManager.ACTION_SCRIPT_FILE`, checked with `javap` on
  `lib/intellij.platform.ide.impl.jar` of 263.8311.100). The test `tearDown` deletes it.
- **Result: §6.1 stands.** Customizations are installed into the IDE's plugins folder and replaced live under the
  same jar name. Loading from our own folder is not needed.

### 18.21 Compose load proof (2026-11-28, light test on IU 263.8311.100)

Spec §11's second proof, kept in the repo as `src/test/kotlin/com/gafner/monet/engine/ComposeLoadProofTest.kt`. The
customization goes through the real pipeline: `SnapshotCopier` → `DescriptorRules` (descriptor declares the platform and
the fixed Compose/Jewel block of §6.2) → `compileClasspath` (declared-only, nothing unresolved) → our bundled 2.4.21
compiler in its own process with `-Xplugin=` the Compose compiler plugin (1.6–1.8 s) → `PluginPackager` (read back with
the IDE's loader) → `installAndLoad` into the test sandbox. Its source has `@Composable fun Hello()` (a red
`Box(Modifier.fillMaxSize())`) and a plain `fun renderOnce(): Int` that composes it once into a 16×16
`ImageComposeScene` (present in the bundled `intellij.libraries.compose.foundation.desktop`, so the no-op-applier fallback
was not needed), renders it to a Skia image and counts red pixels.
Command: `./gradlew :test --no-scan --tests '*PluginPackagerTest*' --tests '*ComposeLoadProofTest*'` → 5 tests, 0 failures.

- **Loads live: yes.** `InstallResult.Loaded`. `proof.HelloKt` is defined by the customization's `PluginClassLoader`;
  `ImageComposeScene` resolves through it to the IDE's own loader (`PathClassLoader` in the light test), so the jar
  carries no Compose.
- **Composes and draws: yes.** `renderOnce()` checks that `Hello()` ran and returns **256 red pixels of 256**.
  Skiko's native library loaded in the headless test JVM without any setup.
- **Unloads and the class loader is collected: yes, but only with two pieces of Compose housekeeping done outside the
  customization.** A plain (non-Compose) customization's loader is collected without either (checked with a throwaway
  test). Without them the Compose one stays reachable; the paths below come from the IDE's own class loader analysis
  (`AnalyzeClassloaderReferencesGraph` on a heap dump, the same one `DynamicPlugins` uses), which the test now prints when
  collection fails:
  1. **A static exception in Compose.** `androidx.compose.ui.Actuals_skikoKt.<clinit>` does
     `PostDelayedCancellationException = CancellationException("PostDelayedCancellationException")` and keeps it in a
     static field. A Java exception's stack trace keeps the classes of its frames alive, so whoever first touches that
     class (here `renderOnce`, the first Compose drawing in this JVM) is pinned for the life of the IDE. Path:
     `PathClassLoader.classes → Class (Actuals_skikoKt) → static CancellationException → backtrace → Class → PluginClassLoader`.
     Fix used: initialize `Actuals_skikoKt` (`Class.forName(…, true, <Compose's loader>)`) before the customization runs,
     from a stack with no customization frame.
  2. **Pending global snapshot writes.** Closing the scene writes global Compose state (its semantics owners) after its
     own `GlobalSnapshotManager` registration is gone, and nothing else in the light test has Compose UI registered, so
     nobody calls `Snapshot.sendApplyNotifications()`. Path: `Class → GlobalSnapshot.modified → SnapshotStateSet →
     SemanticsOwner → LayoutNode → RootNodeOwner → coroutineContext → JobImpl → JobCancellationException → backtrace →
     Class → PluginClassLoader` (the job was cancelled from inside `renderOnce`). Fix used: call
     `Snapshot.sendApplyNotifications()` after the uninstall.
- **What this means for the engine (not built yet; for the controller and Jonathan to place in a task):**
  before the first Compose customization runs, initialize `androidx.compose.ui.Actuals_skikoKt` from a stack that holds
  neither a customization's frames **nor ours** (otherwise our own plugin is the one pinned and cannot be unloaded or
  updated; one way not tried yet: a fresh thread whose `Runnable` is a JDK-made proxy of `Class.forName`); and call
  `Snapshot.sendApplyNotifications()` after every unload of a Compose customization. In a real IDE that already shows
  Compose UI, both may already be done by the IDE, but nothing guarantees it. Without them the unload itself still
  succeeds (`UNINSTALLED`, and §18.20's replace still works); only that loader's memory is not freed.
- **Result: the light tier can cover Compose recipes,** with the two steps above written into the engine. The proof was
  not weakened: the test still requires `Loaded`, a real render (pixels > 0) and a collected class loader within 10 s.
- **In the engine (Task 16, 2026-11-28).** Both steps live in `engine/PlatformUiQuiescer.kt`. (a) `warmUpCompose()` runs
  once when the engine service starts, and the queue waits for it before its first job. It finds `Actuals_skikoKt`
  through the platform's Compose loader without initializing it (`Class.forName(…, false, loader)`), then calls its
  no-op `removePost(null)` on a **new thread whose stack holds only JDK frames**: the `Runnable` is
  `MethodHandleProxies.asInterfaceInstance(Runnable, mh)` of a method handle from `MethodHandles.publicLookup()`
  (`removePost` is not caller-sensitive, so no class of ours is bound into the handle), run through a `FutureTask` on
  a plain `Thread`. `Snapshot`'s statics are initialized the same way (`Snapshot.Companion.getCurrent()`). (b)
  `afterUninstall` calls `Snapshot.sendApplyNotifications()` on the EDT after every uninstall of a customization.
  **How "none of Monet's classes" was proved** (inside `EngineEndToEndTest.testReplacedComposeCustomizationIsCollected`,
  after it asserts that the replaced Compose build's loader is collected with no test-side housekeeping): the test
  defines a fresh copy of `Actuals_skikoKt` in a throwaway loader and keeps it reachable (as the platform keeps the real
  one), and initializes it through the production `initializeActualsOffStack`, called from a class `w.Caller` of a
  second throwaway loader that stands for ours. That caller loader is collected (GCWatcher, 10 s), and the kept
  exception's stack is `[Actuals_skikoKt, Unsafe ×2, DirectMethodHandle ×3, Executors$RunnableAdapter, FutureTask,
  Thread]`: no `com.gafner.monet.*` frame, no `w.*` frame. The control: a second copy initialized by `Class.forName(…,
  true, …)` from `w.Caller`'s own stack has `w.Caller` (and the test's frames) in that stack, and its caller loader is
  **not** collected within 3 s, so the GC check does see such a pin. Clearing the exception's stack trace was not used:
  `setStackTrace` does not drop the hidden backtrace that holds the classes, and reaching that field needs
  `--add-opens java.base/java.lang`.

### 18.22 Engine service, UI quiescer, throwing loads (2026-11-28, light tests on IU 263.8311.100)

Task 16, kept as `EngineEndToEndTest` and `PlatformUiQuiescerTest`. Command:
`./gradlew :test --no-scan --tests '*EngineEndToEndTest*' --tests '*PlatformUiQuiescerTest*'` → 13 tests, 0 failures.

- **Modal probe: confirmed.** On the EDT in any modality (`Dispatchers.EDT + ModalityState.any().asContextElement()`),
  `ModalityState.current()` is `ApplicationImpl.getCurrentModalityState()` = `LaterInvocator.getCurrentModalityState()`,
  which is not `nonModal()` while any modal entity is entered, with or without a window. Light tests are headless (no AWT
  dialog can be shown), so the test enters one with `LaterInvocator.enterModal(Object)`; `waitForQuiet(300 ms)` answered
  `Blocked("a dialog")` after 0.3 s (no showing modal `Dialog`, so no title). Pitfall: leaving it again needs an EDT
  dispatch **in any modality** too; a plain `withContext(Dispatchers.EDT)` waits behind the modal state forever (seen as
  a hung `tearDown`).
- **Plugins page (approach, checked in the real IDE by Task 23):** a showing `Dialog` or a window for which
  `SettingsNonModalDialog.isSettingsWindow(w)` is true, containing a showing `SettingsEditor` whose
  `getSelectedConfigurableId()` is `PluginManagerConfigurable.ID` (`"preferences.pluginManager"`), or a showing component
  of `com.intellij.ide.plugins.newui` (the page opened on its own through `ShowSettingsUtil`). `getSelectedConfigurableId`
  is public on `SettingsEditor` in 263 (javap).
- **Tool windows in light tests:** the headless `ToolWindowHeadlessManagerImpl.MockToolWindow` is never visible and its
  `show`/`hide` do nothing, so the tests replace the light project's `ToolWindowManager` with a subclass of the headless
  manager whose one test tool window keeps its visibility.
- **A plugin that throws while it loads still loads in 263.** `DynamicPluginsSupportImpl` wraps the
  `DynamicPluginListener` publications in `runSafe` (catch, `LOG.error`), and `ExtensionPointImpl` catches and logs what
  an extension listener throws; `PluginInstaller.installAndLoadDynamicPlugin` returns true. So the pipeline now treats an
  error the IDE attributes to the new build during its load (`Report.loadErrors`) as a failed load (spec 6.7: "the last
  good version is back"), and rolls back. The test's v2 declares a `DynamicPluginListener` whose constructor throws: the
  IDE instantiates it to send `pluginLoaded`. In a light test `LOG.error` does not reach the error pool (no
  `DialogAppender`), so the test installs a `LoggedErrorProcessor` that adds the error to `MessagePool` and waits, as the
  IDE's appender does. Open: in the IDE both `DialogAppender` and `MessagePool.addErrorMessage` are asynchronous, so
  `errorsOf` read right after the load can miss an error that is still on its way (gateway follow-up: await
  `DialogAppender`'s and `MessagePool`'s pending jobs before reading).
- **Log records reach the root handlers later, on the platform's log thread.** `JulLogger` hands them over through
  `AsyncLogKt.log`, in order. Seen as a test that read `errors(id)` right after the customization's `warn` and found
  nothing in 2 runs of 6 (the record's time was 1 ms after the read). `CustomizationLogTap` therefore does its class
  lookups on that log thread, never on the caller's; the test waits for the record.

### 18.23 The real IDE: IDE Starter tests (2026-11-28, IU 263.8311.100 and RustRover 263.7307.349)

Task 23, kept as `src/uiTest/kotlin/com/gafner/monet/ui/*` (Starter + Driver 263.8311.100) and the test bridge
`backend/.../testbridge/MonetTestBridge.kt` (refuses unless `-Dmonet.testBridge=true`). Each test launches its own sandboxed
IDE with the built zip, `-Didea.is.internal=true` and a temporary `user.home`. Commands: `./gradlew uiTest --no-scan` and
`./gradlew uiTestRustRover --no-scan`. Never put Starter's folder name (`ide-tests`) on the same command line: its
KillOutdatedProcesses killed one of these Gradle runs (exit 143) when a cleanup command in the same shell line named it.

- **The IDE's own unload check, read here.** 263.8311.100 IU uses `AwaitClassloaderUnloadAsyncPostReconfiguration` (registry
  `dynamic.plugins.support.await.classloader.unload.strategy`, default `asyncPostReconfiguration`): 3 s after an unload whose
  class loaders are not collected at once it tries GC for up to 15 s, then logs `WARN - #c.i.i.p.AwaitClassloaderUnloadStrategy -
  Plugins that were expected to unload but are still referenced:` followed by one descriptor per line, and shows "Restart
  advised" / "'<name>' plugin didn't unload fully, …" (group "Plugin Update Results", project null). So the tests wait 25 s after
  the last unload (that, and Monet's own 20 s weak-reference check, plus margin).
- **New: a re-applied customization ran its OLD classes (fixed in the gateway).** Plugin class loaders read their jars through
  `ZipFilePool.PATH_CLASSLOADER_POOL` (`PathClassLoader`'s resource-file factory), which in the IDE is a `ZipFilePoolImpl` that keeps
  every opened jar by its `Path` for the whole session and has no call to forget one. A customization is always installed as the
  same `monet-<hash12>.jar`, so the new build's loader was handed the old build's cached (mapped) jar: the descriptor said version
  2, the classes answered "v1" (tool window and Compose fixtures alike, with and without hide-before-unload). Light tests never
  saw it: they run without that cache (§18.20). `Platform263Gateway` now drops the jar's entry from the pool's map (reflection on
  its private `pool` field) before every install and after every uninstall. If a cache is set but its shape is unknown,
  `installAndLoad` refuses the live load ("restart to load the new version") instead of loading stale classes. With it, every
  changed apply in these tests runs the new code (`callStatic` → "v2"). The light tests' plugin class loaders do not read through
  the cache even when `PATH_CLASSLOADER_POOL` is set (checked: a gateway replace runs the new classes there with or without the
  drop), so `GatewayZipCacheTest` pins the dependency on the cache class itself: a jar read through `ZipFilePoolImpl` is served
  stale after the file is replaced, and served fresh after `dropFromClassLoaderPool` (that test fails with the drop disabled);
  `ZipFilePoolImpl` still has its `pool` map; a cache without it makes `installAndLoad` answer `NeedsRestart`.
- **(c) Visible tool window, the negative control: no leak without hide-before-unload.** Apply, show the tool window, restart
  (it comes back visible from the saved layout, checked), apply a changed version with `setSkipHideBeforeUnload(true)`, remove:
  no "still referenced" line, no "Restart advised", no note — for the Swing fixture and for the Compose/Jewel one. The detectors
  do work: with the old build's `Marker` class pinned from the test bridge on purpose, all three fire (the log line naming
  `com.gafner.monet.c.a80ea2e8e990, version=1`, the notification, and the note "old version still in memory; a restart frees it").
  So spike finding 2 (263.8311.30) does not reproduce on 263.8311.100 with these fixtures, and `negativeControlWithoutHideFails`
  is `@Disabled` with that reason until a ruling: the positive leak test (2 fixtures) passes, but it cannot show that hiding is
  what frees the build.
- **The bridge stays off platform internals.** `PluginManager.findEnabledPlugin` is `@ApiStatus.Internal` in 263 too (`javap`
  without `-v` does not show it; the sources do), so `callStatic` reads the class loader through `Platform263Gateway.classLoaderOf`.
  Checked against the 263 sources: every other platform member the bridge calls is public API. The Driver stubs of the test JVM
  (`DynamicPlugins`, `DisabledPluginsState`, `PluginsMissingUpdateSourceNotifier`, `ActionCenter.expireNotifications`) are internal,
  which is allowed for test code.
- **(d) Monet's own unload with the link running: leaked, fixed.** First run: port closed, run file gone, no compiler process,
  but the IDE listed `Monet.backend`, `com.gafner.monet` and `Monet.shared` as still referenced. Its heap analysis
  (`ide.plugins.analyze.snapshot`, `AnalyzeClassloaderReferencesGraph`): `Global JNI → PathClassLoader → FSRecordsImpl.
  fileIdIndexedStorages → FastLongFileAttributeAccessor → MappedFileStorageHelper → MMappedFileStorage.closeStackTrace
  (Exception) → backtrace → Class → PluginClassLoader (Monet)`. The platform's install and uninstall turn the file-based index
  off and on; a storage closed then keeps the stack of its `close()` for the life of the IDE, and our coroutine's frame was on
  the EDT's stack under `PluginInstaller`. The gateway now runs `installAndLoadDynamicPlugin` and `uninstallDynamicPlugin` as a
  `FutureTask` of a JDK-made proxy of a method handle through `invokeAndWait` (no Monet frame on the EDT's stack, as the Compose
  warm-up in §18.21); the method handle is guarded by `Job.isActive` (also a method handle), so work the EDT reaches after the job
  was cancelled (our unload cancels the engine's scope) never calls the platform. The rare "loaded but disabled on disk" uninstall
  keeps the old one-block path. After it: "Successfully
  unloaded plugin com.gafner.monet (no strong references to classloader in .hprof file)", and `ownPluginUnloadsCleanlyWithLinkRunning`
  passes. Its final form: apply, a changed apply and a remove (install and uninstall both from the engine), then a Compose apply
  whose `K2JVMCompiler` process is running when Monet is unloaded; that apply is held after its compile by a test gate
  (`CustomizationEngine.holdSwapsForTests`, test bridge only), so it cannot install before the unload. After the unload the port is
  refused, the run file is gone, the compiler process is gone and that build never loads, and the IDE names no class loader of
  Monet. A platform call that ran on the EDT returns its result even when the job was cancelled meanwhile; only one the EDT
  skipped (job no longer active) is a cancellation.
- **(b) An old-branch build after an IDE upgrade: 263 keeps the incompatible descriptor in the plugin set.** With the installed
  jar rewritten to `since-build="253"` / `until-build="253.*"` and the record's `builtForBranch` to 253, the IDE refuses the jar
  at startup but `PluginManagerCore.getPlugin(id)` still returns it, not loaded, so `inPluginSetNotLoaded` was true and the
  rebuild ended "restart needed: a restart finishes switching it on" (every post-upgrade rebuild would have). `inPluginSetNotLoaded`
  now excludes `PluginManagerCore.isIncompatible(descriptor)`. Then the rebuild installs and loads live (state "loaded",
  `builtForBranch` 263, the installed jar's `since-build` 263, one descriptor), and the next changed apply swaps live too.
- **(a) A customization found disabled at startup, then switched on without a restart.** As planned: state "switched off in Plugins
  settings", `wanted=false`, not loaded, one descriptor; after `DisabledPluginsState.enable` the apply ends `RESTART_NEEDED`
  ("a restart finishes switching it on"), no exception, still one descriptor; after the restart it is loaded. A *failed live load*
  leaving a descriptor behind was not set up in the real IDE here (no throwing fixture); every replace and remove in these tests
  left exactly one descriptor or none.
- **(e) A platform-built popup from a customization's action is neither closed nor freed.** A customization action that shows
  `JBPopupFactory.createActionGroupPopup` with its own actions: the popup stayed showing across a changed apply (2 showing
  windows before and after), and the old build was reported still referenced (log line and note). `closeOwnedWindows` only closes
  windows whose own class, dialog wrapper class or popup content class is the customization's; this popup's content is the
  platform's list. Not changed here (Task 16's "close only what the customization owns" ruling): needs a ruling (for example,
  cancel every showing `JBPopup` before a swap).
- **Settings is non-modal by default in 263.8311.100.** `ShowSettingsUtil` opens it as `NonModalWindowWrapper$FloatDialog`
  (MODELESS, title "Settings – <project>") through `SettingsNonModalDialogFactory` (advanced setting
  `ide.ui.non.modal.settings.window`). Such a window on another page does not block an apply (LOADED, 3.7 s); on the Plugins page
  it blocks at once (1.6 s; baseline apply 3.6 s). With `-Dide.ui.non.modal.settings.window=false` Settings is a modal dialog:
  the apply ends BLOCKED "a dialog is open in the IDE (Settings)" after 12.0 s (10 s wait + the build), and on the Plugins page
  BLOCKED "(Settings, the Plugins page)" after 2.3 s.
- **Update source (§6.5).** `platform.enable.plugin.update.source.feature` is on. Under `idea.is.internal=true` the IDE also
  switches the notice off (`platform.disable.plugin.update.sources.ui.and.filtering.for.internal.users`, default true), so the test
  IDE sets that key false. Then, after an apply and the IDE's own check run again (`PluginsMissingUpdateSourceNotifier.notify`),
  the one "Cannot update plugin" notice names only the control plugin dropped in by hand: "Unable to identify where UI-test Control
  Plugin was installed from." Neither Monet nor the customization is named. No such notice was showing right after startup.
- **Restarts.** Two applied customizations come back loaded with the same applied hash and `lastLoadedAt` (nothing compiled or
  installed again), report "loaded: <name>", and no dialog is open. A source edited while the IDE is stopped: still the applied
  build running ("v1"), `changedSinceApply` true, the startup note "Changed since the last apply".
- **A "jetbrainsd.app is damaged and can't be opened" dialog during the runs (macOS).** Seen on screen while a test IDE showed the
  Compose fixture. The bundled plugin "JetBrains OS Integration" (`com.intellij.platform.daemon`, `plugins/platform-daemon-plugin`)
  unpacks `jetbrainsd_mac_aarch64.tar.gz` into `<user.home>/Library/Application Support/JetBrains/Daemon/bundles/extract/jetbrainsd-<uuid>`
  at every start, launches `jetbrainsd.app` from there and deletes that folder right after ("Daemon bundle extracted …",
  "Successfully launched …", "Deleted directory …" from `c.j.d.c.DaemonClient` in idea.log); with a fresh temporary `user.home`
  per test it is unpacked and launched anew each time. The Starter-downloaded builds carry no `com.apple.quarantine` here (`xattr -r`
  on `cache/builds/IU-263.8311.100` and `RR-263.7307.349` finds none), so Gatekeeper's quarantine check is probably not the trigger:
  most likely Gatekeeper judging a just-unpacked, then deleted helper bundle (not proven). No system property or registry key turns
  the launch off (its keys only cover discovery, URI handling, heartbeats and SSH). Fix in `MonetStarterSupport`: every Monet test
  IDE starts with that plugin disabled (`disabled_plugins.txt`), so jetbrainsd is never unpacked or launched (no `DaemonClient` or
  `jetbrainsd` line in idea.log); in addition `com.apple.quarantine` is stripped (`xattr -dr`) from Starter's own build folder
  (`…/cache/builds/<product>-<build>` only, macOS only, failures ignored) before each launch. Nothing Monet tests needs that plugin.
- **RustRover.** `uiTestRustRover` launches RustRover 2026.3.1.1 (263.7307.349), downloaded by Starter into its own folders
  (`RustRover-2026.3.1.1-aarch64.dmg`), driven by the 263.8311.100 Starter/Driver jars: the Compose/Jewel tool-window fixture
  compiles with the bundled compiler and loads (LOADED, the tool window shows). The RustRover installed on this machine was not
  touched.

---

## Sources

- Forum: [Kotlin Notebook Meets IntelliJ Platform (thread 2462)](https://platform.jetbrains.com/t/kotlin-notebook-meets-intellij-platform-advancing-ide-plugin-development/2462)
- Blog: [Kotlin Notebook Meets IntelliJ Platform: Advancing IDE Plugin Development](https://blog.jetbrains.com/platform/2025/08/kotlin-notebook-meets-intellij-platform-advancing-ide-plugin-development/)
- Blog: [Kotlin Notebook Sunset](https://blog.jetbrains.com/idea/2026/06/kotlin-notebook-sunset/)
- SDK docs: [Kotlin Notebook Integration](https://plugins.jetbrains.com/docs/intellij/tools-kotlin-notebook.html)
- SDK docs: [Alternatives to Implementing a Plugin](https://plugins.jetbrains.com/docs/intellij/plugin-alternatives.html) (not read in depth)
- Repo: [dkandalov/live-plugin](https://github.com/dkandalov/live-plugin): `README.md`, `resources/META-INF/plugin.xml`,
  `resources/META-INF/mcp-server-integration.xml`, `src/main/liveplugin/implementation/actions/mcp/LivePluginToolset.kt`,
  `src/plugin-api-kotlin/liveplugin/{actions,toolwindows,widgets,disposable}.kt`
- Repo: [Kotlin/kotlin-notebook-intellij-platform](https://github.com/Kotlin/kotlin-notebook-intellij-platform)
- Local: platform sources `idea-262.11879.100-sources.jar` (`com/intellij/mcpserver/toolsets/**`, `RegisterToolWindowTask.kt`);
  `javap` on `IntelliJ IDEA.app/Contents/lib/intellij.platform.ide.jar` (263.8311.30)
