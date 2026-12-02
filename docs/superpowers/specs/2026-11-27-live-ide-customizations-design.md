# Live IDE customizations from Claude Code: design

Date: 2026-11-27
Status: **third version, approved by Jonathan on 2026-11-28** (after review round 1, §14). Six reviews
(platform calls, Claude Code mods, security, architecture, testing, agy) are folded in. Part 1 (step 0, step 0b, step 1 part 1, §11) is built on the branch
`feature/live-customizations-part1` (2026-11-28): tier a (check, 337 tests: backend 213, root light tests 107, connector 17) and
tier b (IDE Starter: 11 IntelliJ IDEA tests of which 1 deliberate skip, 1 RustRover test) pass the `verifyTestCounts` gate, and
`claude plugin validate` / `claude plugin test` pass (11 tests). The by-hand checklist A to G
([`docs/testing/by-hand-checklist.md`](../../testing/by-hand-checklist.md)) is still **pending, by hand (Jonathan)**. Part 2 is not
built. The implementation plan for step 0 and step 1, part 1 (§11) is written against this version:
[`docs/superpowers/plans/2026-11-27-live-ide-customizations-part1.md`](../plans/2026-11-27-live-ide-customizations-part1.md).
Research and spike results: [`docs/research/2026-11-25-live-ide-ui-findings.md`](../../research/2026-11-25-live-ide-ui-findings.md)
(sections are referred to below as "findings §N")

Each decision below is marked **(decided)** when Jonathan made it in the conversation, or **(my call)** when
Claude filled it in. Anything marked "my call" can be changed without redoing the rest.

---

## 1. Intent

A developer using a JetBrains IDE says to Claude Code "create a tool window with a button that…", "add a settings
page for…", "show a gutter icon on…", and the UI appears in their running IDE within seconds, without a restart,
and is still there after one.

**Why:** JetBrains sunset Kotlin Notebook (no build for 2026.3+), which was the official way to try Platform code
inside a running IDE. LivePlugin fills part of the gap, but it stops at what has a "register this now" call:
actions, tool windows, status bar widgets. Most of what makes an IDE feel customized is declared in `plugin.xml`
(settings pages, editor tabs, gutter icons, Search Everywhere…), and LivePlugin has no path for those, no Compose,
and no handling of remote development (findings §8, §10).

**Shape (decided):** a pair.

1. **Our own JetBrains IDE plugin.** It does not depend on LivePlugin.
2. **A Claude Code plugin** that teaches Claude how to use it and connects Claude Code to it.
3. **Either half brings in the other.** Whichever one the user installs first offers to install the other and link
   the two, in one visible step, the way other Claude Code plugins ask to "connect". Never silently.

**Audience (decided):** developers who use JetBrains IDEs. Personal use for now. Publishing may come later, so
nothing here should block it, but nothing here is built for it either.

**Name:** Monet, after Claude Monet, who planted his own garden at Giverny and then painted it for decades: you
shape your own place, then live in it. It replaced the working name AIntelliJ on 2026-11-28, before the first
commit, because Marketplace does not allow "IntelliJ" in plugin names and the plugin also runs in RustRover. The
name carries the link to Claude without using the trademark. The research files under `docs/research/` are dated
records and keep the old name.

---

## 2. Goals, non-goals, anti-goals

### Goals

- From Claude Code, create, change, disable and remove IDE customizations live, with no restart in the normal case.
- Cover these kinds of UI **(decided)**: dialogs and forms, settings pages, custom editor tabs, gutter icons and
  inlays, floating editor toolbars, Search Everywhere entries, project view decorations, Compose/Jewel UI, themes.
  Plus what LivePlugin already does: actions, menu items, tool windows, status bar widgets.
- Customizations survive an IDE restart **(decided)**.
- **Install and connect (decided).** After installing either half, one visible step brings in the other and links
  them. The user does not wire anything by hand.
- Works in any JetBrains IDE of the supported version, not only IntelliJ IDEA. Checked in IntelliJ IDEA and
  RustRover.
- Works on desktop and in remote development **(decided: "both")**. Desktop is built first; see §11.
- Claude gets real feedback: compile errors with file and line, runtime exceptions, and a way to look at the result.

### Success looks like

- "Create a tool window with a button that shows the current branch" → visible in the IDE about 10 seconds after
  Claude finishes writing the code. In the spike, compile took 2 s and live load 0.5–0.7 s (findings §13).
- Every kind of UI in the list above has a recipe that compiles, loads and unloads cleanly in the test suite.
- Restart the IDE: the customizations are still there.
- Removing a customization leaves no trace in the IDE and, in the normal case, needs no restart.
- Starting from Claude Code, for an IDE that does not have our plugin yet: one question, one IDE restart (none once
  the IDE plugin is published), and Claude Code says it is connected. In v1 this works where the plugin is already
  on the machine: in another linked IDE, or as a local build.
- Starting from the IDE with only the IDE plugin: one click, and the next Claude Code session is connected.

### Non-goals (v1)

- Publishing customizations to Marketplace, or sharing them with a team.
- Project-local customizations checked into a repository. A customization is IDE-wide, like any plugin.
- A sandbox. Customization code runs with the same rights as any installed plugin.
- Script languages other than Kotlin.
- IDE versions before 2026.3. Android Studio and Fleet are untested.
- AI agents other than Claude Code. The tools reach Claude through the Claude plugin only. Offering them through
  the IDE's own MCP server as well is left out of v1: that path would go around every rule of the link (§7.2), so
  it needs its own approval step in the IDE first.
- Places where mods do not run (§3): switched off by an organization or by the user, `--bare` or `--safe-mode`,
  an untrusted folder, WSL, or a Desktop SSH session without the plugin on the remote machine. The connector is a
  mod.
- The Claude Desktop app, the VS Code extension, Windows and Linux are not tested in v1. Nothing is designed to
  exclude them.

### Anti-goals (a failure even if it technically works)

- **It disturbs the rest of the IDE:** unloads or changes other plugins, forces a restart, freezes the UI, or leaks
  memory without saying so.
- **It does things the user cannot see:** a silent install of either half, or a customization that is running but
  listed nowhere.
- **It nags.** An offer the user declined comes back on its own.
- **Claude has to learn a private helper API.** Claude writes ordinary IntelliJ plugin code. That was the reason for
  picking the approach in §4.1.
- **It works only in IntelliJ IDEA.**
- **The loop is slow.** A small change should take seconds from "apply" to visible.

---

## 3. Constraints (facts we checked)

| Fact | Consequence | Source |
|---|---|---|
| Most target UI kinds exist only as `plugin.xml` extension points. There is no public "add this extension now" call | A customization needs a real `plugin.xml`, loaded as a real plugin | findings §9 |
| All needed extension points are declared `dynamic="true"` in 2026.3.1, also in `frontend-split.jar` | Loading and unloading without restart is allowed by the declarations | findings §11 |
| Every load-a-plugin-live entry point is `@ApiStatus.Internal` | We isolate those calls in one layer and re-test on every IDE version (§9) | findings §9, §13 |
| The spike loaded a plugin from a scratch folder with `DynamicPlugins.loadPlugin`. It never **installed** one, and never replaced an installed one. `PluginInstaller.installAndLoadDynamicPlugin` returns false if the old version is still loaded, and returns true **without loading** if the id is disabled | Every apply takes the old build fully out before the new one goes in (§6.3), and the exact install path is proved by a test before anything is built on it (§11, step 0b) | `PluginInstaller.kt:474-529` (263.8311), review round 1 |
| The Plugins page's "Install from disk" always asks for a restart when it replaces an installed version, and shows its own consent dialogs | The engine never uses that path; it uses the low-level install call | `PluginInstaller.kt:302-400` |
| A non-bundled plugin with no `<dependencies>` entries is treated as an old-style plugin: tied to the Java plugin in IntelliJ IDEA, and not loaded at all in other IDEs | The engine makes sure every customization declares the platform (§6.1) | `PluginCompatibilityUtils.kt` (263.8311) |
| A plugin's code sees only the modules and plugins its descriptor declares, plus the core. Many modules in the IDE's `lib/` are optional | The compile classpath is built from what the descriptor declares, not from every IDE jar (§6.2) | SDK `modular_plugins.md`, core `plugin.xml` |
| The Kotlin compiler exists only in IDEs that bundle the Kotlin plugin. RustRover has none | We bundle our own compiler. No `<depends>org.jetbrains.kotlin` | findings §12 |
| Kotlin stdlib, Compose runtime and Jewel ship in every IDE. Compose UI is itself a bundled plugin (`com.intellij.modules.compose`) that a user can switch off | Compiled code runs everywhere; we ship no runtime libraries. Compose customizations need that plugin on | findings §12, review round 1 |
| `@Composable` code needs the Compose compiler plugin, matched to the compiler version | We bundle `kotlin-compose-compiler-plugin-embeddable` next to the compiler | findings §13 |
| Our compiler must be at least as new as the Kotlin the IDE was built with (IDE 2.4.10, spike used 2.4.21) | One compiler bump per major IDE release | spike |
| A live load applies **every** pending plugin change, not only ours | Pre-flight with the IDE's own "can this be done without restart" check, §6.3 | findings §13, finding 1 |
| A visible tool window keeps an unloaded plugin in memory. The IDE then shows its own "restart advised" notification after about 15 s | Hide before unload; read the IDE's own signal, §6.3 | findings §13, finding 2; `AwaitClassloaderUnloadStrategy.kt` |
| Load and unload run on the UI thread with a short modal progress that cannot be cancelled | An apply waits for the IDE to be free of open dialogs, with a time limit (§6.3) | `DynamicPlugins.kt:195-257` |
| The IDE's "plugin update source" feature warns about plugins it cannot place, ours included | Give each customization, and our own plugin, an update source, §6.5 | findings §13, finding 3 |
| On a major upgrade the IDE asks Marketplace about every non-bundled plugin id it imports | Customization plugin ids carry no words the user chose (§6.1) | `ConfigImportHelper.java:1130` |
| A Claude Code plugin has no "run this on install" hook | Bringing in the IDE plugin is a step the user starts, not part of installing the Claude plugin | findings §14 |
| A Claude Code plugin can carry a **mod**: code that runs inside Claude Code. It can draw a row with buttons above the prompt, ask a question, read files, run programs, make local HTTP requests and give Claude tools | The Claude plugin can offer "Install and connect" itself and reach the IDE without a helper program | findings §16, §17 (spike) |
| A mod's own work for one event may take at most 10 s, not counting time spent waiting inside mods API calls. One HTTP request may take 30 s. An interrupt cuts a request in flight. `$.fs` reads and writes at most 4 MiB per file; `$.process.run` defaults to 30 s and allows up to 10 min | Presses only start work; long work is a job that Claude can pick up again (§7.2); big files are copied by system programs with an explicit time limit (§8.2) | Claude Code mods reference "Limits"; findings §17 |
| A mod tool is answered in one of two places: before the permission check (`tool.call`) or after it (`tool.run`, from Claude Code 2.1.326) | The connector answers its tools only in `tool.run`, so the user's allow, ask and deny rules hold | mods reference "Tools"; spike `register.tsx` |
| Claude Code runs read-only shell commands such as `cat` without a prompt in every mode | A mod can refuse Claude's **file tools** in a folder, but cannot keep a file from Claude's shell. The token is not a secret from Claude (§8.5) | Claude Code permissions docs |
| The IDE reads its plugins folder only at startup. A running IDE installs a plugin only by id, from Marketplace or a repository it already knows | An unpublished IDE plugin installed from outside needs one IDE restart (§8.2) | findings §14 |
| Every running 2026.3 IDE writes a small file with its exact folders, build and open projects. A closed IDE has no such file | The Claude side finds the right IDE and its plugins folder without guessing; a closed IDE is reachable only if it was seen running before (§8.2) | findings §14 |
| The Claude Code CLI installs a plugin from a local folder without asking anything, and reads such a plugin in place | The click in the IDE is the only consent step, and the folder must stay at a stable path | findings §14 |
| The IDE's own MCP server is off by default, and its own channel for handing skills to agents is closed to outside plugins | We do not depend on either | findings §14, §15 |
| The tools reach Claude as text | A screenshot is returned as a file path | findings §16 |
| Claude Code asks before Claude reads or edits files outside the session's folders. The user can add a folder with `/add-dir`. Whether a mod can add one for the user is **not verified** (no mods API call for it is documented) | The connector offers the work folder once (§7.3); a test in step 0b decides whether it adds it or tells the user the command | Claude Code permissions docs; review round 1 |
| Claude Code can allow a tool only by its name, not by what is passed to it | Each tool has to be safe to allow as a whole (§7.1) | review |
| Mods do not run under `--bare`, `--safe-mode`, `disableAllHooks`, managed "managed mods only" settings, in an untrusted folder, in WSL sessions, or in Desktop SSH sessions with a mod installed only locally. On this machine `claude plugin test` reported that mods were switched off by a saved rollout switch | The connector cannot work there (§2), and step 0b records whether mods run on this machine | mods overview and admin docs; review round 1 |
| This repo is the JetBrains split-mode template: `shared` / `frontend` / `backend` modules with RPC, targeting 2026.2.4, Kotlin 2.4.0, with a chat sample. Its backend module depends on the Java module `intellij.java.frontback.psi` and the Kotlin plugin | We keep the module layout, retarget to 2026.3.1, delete the sample and drop all Java and Kotlin dependencies (§11) | repo |

---

## 4. Approaches

### 4.1 Turning Claude's code into running IDE UI

Three ways were laid out.

| | 1. Script runner | 2. Mini-plugin factory | 3. Gradle project per customization |
|---|---|---|---|
| What Claude writes | One `.kts` script calling helpers we provide (`settingsPage {}`, `gutterIcon {}`…) | Ordinary plugin code: Kotlin classes plus a `plugin.xml` | A full Gradle plugin project |
| How it gets into the IDE | Compiled and run; helpers register extensions through a test-only call | Compiled, packed as a jar, installed and loaded live as a real plugin | Built by Gradle, then loaded |
| Speed per change | About 1 s | A few seconds | 10–30 s, minutes the first time |
| Coverage | Only what we wrote a helper for | Every extension point the IDE has | Everything |
| Survives restart | Scripts must run again at startup | Yes, it is an installed plugin | Yes |
| Publish later | Convert each script to a plugin | Upload the jar | Ready |
| Main cost | A helper to write and maintain per feature; Claude must learn our helpers | Relies on internal load/unload calls; a restart is the fallback when a live load is refused | Needs a JDK; far too heavy for "add a button" |

**Picked: 2, the mini-plugin factory (decided).** Most of the target list is extension points, so with 2 a new
kind of UI costs us nothing, while with 1 each one is a new helper. It also gives "survives restart" and "publish
later" for free, and Claude writes the kind of code it already knows.

Its risk was the internal loader. A throwaway spike in IntelliJ IDEA 2026.3.1 settled that: compile, live load,
unload and reload all worked, and it surfaced the three rules in §6 (findings §13).

### 4.2 How Claude Code reaches the IDE

| | 1. The IDE's own MCP server | 2. A helper program in the Claude plugin | 3. A mod in the Claude plugin |
|---|---|---|---|
| How | Our tools are added to the IDE's built-in MCP server. The user switches that server on and wires it into Claude Code | The Claude plugin starts its own small MCP server, which finds the IDE and passes calls on | Code inside Claude Code finds the IDE, gives Claude the tools and passes calls to a small local endpoint of our IDE plugin |
| What the user wires by hand | The IDE's MCP server, which is off by default | Nothing | Nothing |
| Can it ask "Install and connect"? | No | Only in the middle of a tool call | Yes: a row with a button, a question, a command |
| Extra program on the machine | None | Node or Java to run the helper, one process per session | None |
| Tool names | Depend on what the user called the server | Fixed | Fixed |
| Main cost | The setup is the weak spot. A user who already wired the IDE sees nothing new | A runtime to depend on | Mods are a new part of Claude Code (2.1.287 and later) and an organization can switch them off |

**Picked: 3, the mod (decided,** after a throwaway test proved it: findings §17**).** The IDE plugin answers on its
own local endpoint instead of the IDE's MCP server **(my call)**: it removes the dependence on a server that is off
by default, and a user who already wired the IDE into Claude Code does not see the IDE's whole tool list twice.

### 4.3 How the IDE plugin gets installed from the Claude side

| | A. Place the files | B. Ask the running IDE | C. Guide the user |
|---|---|---|---|
| How | Unpack the plugin zip into the IDE's plugins folder | Hand the IDE an install link (new in 2026.3); it shows its own dialog | Open Settings → Plugins; the user picks "Install Plugin from Disk" |
| Restart | Always | None on first install | None on first install |
| Works unpublished | Yes | No: the IDE must find the plugin by id | Yes |
| Who does this today | JetBrains' Junie CLI | Marketplace's "Install to IDE" button | Claude Code, Gemini CLI |

**Picked: A now, B once the plugin is on Marketplace, C as the fallback (my call).** A is the only automatic way
that works for an unpublished plugin. In v1 the files come from this machine only **(decided)**; see §8.2. Two
ways that install into a running IDE with no restart and no prompt were rejected: both work by running arbitrary
code inside the IDE (findings §14).

**B is the path from 2026.3.1 on (2026-11-29).** The IDE plugin goes on JetBrains Marketplace, so the install link
works, with no restart (`2026-11-29-marketplace-release-and-ci-design.md`).

*(2026-12-02)* The IDE plugin now comes from dorka's custom plugin repository
(`https://dorkag.com/plugins/monet/updatePlugins.xml`), not from Marketplace. The user adds that repository once and installs
Monet from the Marketplace tab; see `2026-11-30-dorka-plugin-repository-design.md`.

---

## 5. The pieces

```
Claude Code                                    JetBrains IDE (one process on desktop)
┌────────────────────────────────┐             ┌─────────────────────────────────────────────┐
│ Claude Code plugin             │             │ Our IDE plugin                              │
│  skill + recipes               │ local HTTP  │                                             │
│  connector (a mod):            │ signed      │  local endpoint ─▶ Engine: snapshot →       │
│   · finds the IDE              │ requests    │                    validate → compile →     │
│   · offers Install and connect │ ──────────▶ │                    package → pre-flight →   │
│   · gives Claude the tools     │             │                    swap → verify            │
└────────────────────────────────┘             │                      │             │        │
        ▲             │ reads                  │                      ▼             ▼        │
        │             ▼                        │             bundled Kotlin    platform      │
        │   private folder: run file ◀─────────│─ written    compiler (own     gateway       │
        │     where the IDE listens, token     │  at start   process, IDE's    (internal     │
        │                                      │             Java)             IDE calls)    │
        │ edits files with its own tools       │                                             │
        ▼                                      │  applied store (in the IDE's config folder) │
work folder: ~/.monet/                     │  Customizations tool window · Setup         │
   customizations/<id>/  plugin.xml, src/,     └─────────────────────────────────────────────┘
                         resources/
   trash/   screenshots/
```

**Three places, kept apart (my call, from the reviews).**

- **The work folder, `~/.monet/`,** holds only what Claude may read and change: customization source, the
  trash, and screenshots. It is the one folder Claude is ever pointed at.
- **The private folder** holds the run files with the link's token, the list of IDEs the connector has seen, and
  the copy of the Claude plugin that Claude Code loads. It is `~/Library/Application Support/Monet/` on macOS
  (never under `/tmp`). Claude is never pointed at it, and the connector refuses Claude's file tools there.
- **The applied store** holds what the engine actually applied: per customization, the snapshot of the source,
  its hash and the built jar. It lives in the IDE's own config folder (`<config>/monet/applied/`), so it
  belongs to that IDE, is carried over on a major upgrade by the IDE's config import, and is not wiped by
  "Invalidate Caches". Claude is never pointed at it.
- All three are created readable by the user only (folders 0700, files 0600, set at creation, not after). At each
  start the engine checks that each is a real folder (not a link), owned by the user, with those rights, and refuses
  to use one that is not.

Why: if they shared one folder, a user who lets Claude edit customization source without asking would also let it
rewrite the connector's own code and what the engine applied. This keeps Claude's **file tools** away from the
token. It does not keep the token from Claude's **shell**: a `cat` of the run file needs no prompt (§3). So the
token proves "this user on this machine", not "the connector". The real limits are on the IDE side (§8.5).

**Vocabulary**

- **Customization:** one thing the user asked for ("Health Panel"). On disk it is a small plugin source folder; in
  the IDE it is a small installed plugin.
- **Engine:** the part of our IDE plugin that turns a customization's source into a loaded plugin, and swaps or
  removes it.
- **Platform gateway:** the one place in our code that touches internal IDE calls (§9).
- **Connector:** the mod in the Claude Code plugin. It links Claude Code to the IDE (§7.3).
- **Link:** the connection between the connector and our IDE plugin (§7.2).
- **Record:** what one IDE remembers about one customization (§6.4).

Our IDE plugin has four parts: the engine, the local endpoint with the tools, the Claude Code setup, and the
customizations tool window. The Claude Code plugin has two: what Claude reads (skill, rules, recipes) and the
connector.

### 5.1 Where each part lives in this repo (my call, from the review)

The repo keeps its `shared` / `frontend` / `backend` modules. On desktop all three load in one process. In remote
development the backend runs on the remote machine, next to Claude Code and the project.

| Part | Module | Why |
|---|---|---|
| Engine, gateway, compiler runner, applied store, records | `backend` | Works on the source and the plugins folder, which are where Claude Code runs |
| Local endpoint, run file, tool handlers, Claude Code setup | `backend` | Same machine as Claude Code |
| Hide and show tool windows, close editor tabs, trigger, screenshot | `backend` | A customization is loaded where the engine runs; its windows belong to that process. Remote screenshots are a step 2 question |
| Notifications | `backend` | The IDE forwards backend notifications to the client |
| Customizations tool window (Compose/Jewel) | `frontend` | UI lives in the client. It talks to the backend through one RPC interface |
| RPC interface and the data it carries | `shared` | DTOs and the interface only, no logic |

Development and tests in step 1 run the IDE as one process (`splitMode = false`). The split-mode run
configuration stays for step 2.

---

## 6. The engine

### 6.1 What a customization is on disk

Source lives in the user's home directory, shared by all IDEs and IDE versions **(my call)**:

```
~/.monet/customizations/<id>/
    plugin.xml          the descriptor, written by Claude
    src/**/*.kt         Kotlin sources
    resources/**        icons, theme files, message bundles
```

- Why the home directory and not the IDE's config directory: the path is the same in every IDE, it survives a major
  IDE upgrade without relying on config migration, and the same customization can be switched on in both IntelliJ
  IDEA and RustRover. Each IDE compiles it for itself, and each keeps its own record and applied store.
- **An id is lowercase letters, digits and hyphens, 1 to 40 characters,** and has to name a real folder directly
  under `customizations/`. Anything else is refused. Renaming is not supported: create a new one and remove the old.
- **The plugin id the IDE sees carries no words the user chose (my call, from the review).** It is
  `com.gafner.monet.c.` followed by the first 12 hex characters of the SHA-256 of the customization id. The IDE
  asks Marketplace about every non-bundled plugin id when it imports settings on a major upgrade (§3); "jira quick
  search" should not be sent there. The name shown in the Plugins page is "Customization: " plus the descriptor's
  name.
- The built jar goes to the IDE's plugins folder as one file per customization, `monet-<hash>.jar` **(my
  call)**. That is what makes it survive a restart with no startup work from us, and it lets a "restart to apply"
  fallback work for free. Compiler output is scratch work in the IDE's system (cache) folder and can be deleted at
  any time; nothing the engine needs later lives there.

**Copying the source (the snapshot).** The engine never reads the source folder in place. It copies it into the
applied store's staging area and works on the copy:

- It walks the folder without following links, opens each file without following links, and accepts only regular
  files and folders. A link, a hard-linked file, a pipe or a device file stops the apply with the path named.
- Limits: at most 2,000 files and 20 MB in all, and the copy has a time limit. A source over them is refused.
- `resources/` may not contain `META-INF/plugin.xml`, any other `.xml` outside `resources/META-INF/` theme files
  and `messages/`, or any `.class`, `.jar` or `.kotlin_module` file. What runs is only what our compiler produced.
- The snapshot's hash is SHA-256 over the sorted list of (relative path, length, content) of every file, so two
  different trees never share a hash.

**Descriptor rules (from the reviews).** Claude writes the descriptor like any plugin author would. The engine
parses it with external entities, DOCTYPE and `xi:include` refused, then keeps only an allowed set of elements
and writes the rest itself:

| Kept from Claude | Set by the engine | Refused, with the element named |
|---|---|---|
| `<name>`, `<description>`, `<extensions>`, `<actions>`, `<applicationListeners>`, `<projectListeners>`, `<resource-bundle>`, `<dependencies>` with `<plugin id>` and `<module name>` entries | `<id>` (above), `<version>` (a counter that goes up on each apply), `<vendor>` (fixed), `<idea-version since-build="263" until-build="263.*">` plus the strict until-build attribute, pinned to the running IDE's branch, and `<plugin id="com.intellij.modules.platform"/>` in `<dependencies>` if missing | `xi:include`, `<depends config-file>`, `<content>`, `<module value>`, `package`, `incompatible-with`, `product-descriptor`, any attribute on `<idea-plugin>` (so no `require-restart`, `implementation-detail`, `use-idea-classloader`), `<application-components>` / `<project-components>`, an action `<group>` without an `id`, a service with `overrides="true"`, a dependency on another customization, and the extension points `httpRequestHandler`, `jbProtocolCommand` and `appStarter` (they open the IDE to the network or to outside commands) |

- A `<dependencies>` entry that this IDE does not have is refused before compiling: "this customization needs the
  Kotlin plugin, which RustRover does not have".
- A Compose customization whose Compose UI plugin is switched off is refused with that reason.
- After packaging, the engine reads the descriptor back from the finished jar with the IDE's own loader, and
  installs only if the id is the one it computed and the jar holds exactly the classes the compiler produced plus
  the allowed resources.

### 6.2 Compile

- The compiler is ours: `kotlin-compiler-embeddable` with its runtime jars, plus
  `kotlin-compose-compiler-plugin-embeddable` of the same version. They are packed inside our plugin's zip, in
  `compiler/`, **outside** its `lib/` folder, so the IDE never loads them into its own process. (The IDE's own
  Kotlin plugin keeps its compiler the same way: findings §14.) The engine finds the folder from our plugin's own
  install path.
- It runs as a **separate process** on the IDE's own bundled Java runtime, so no JDK is needed **(my call)**.
  The spike measured 2 s for a three-class plugin with Compose. A warm compiler daemon is a possible later
  speed-up.
- **The classpath is what the plugin will see at run time (from the review):** the core platform jars, plus the
  jars of every module and plugin the descriptor declares, with their own public dependencies, taken from the
  running IDE's plugin set. Not every jar in the IDE's `lib/`: many of those are optional modules, and code that
  uses one it did not declare would compile and then fail at the first click. That is what makes compile errors
  trustworthy.
- The Compose/Jewel dependency block, used by `customization_create` and the recipes, is fixed: modules
  `intellij.libraries.compose.runtime.desktop`, `intellij.libraries.compose.foundation.desktop`,
  `intellij.libraries.skiko`, `intellij.platform.compose`, `intellij.platform.jewel.foundation`,
  `intellij.platform.jewel.ui`, `intellij.platform.jewel.ideLafBridge`.
- No standard library and no reflection library are added (`-no-stdlib -no-reflect`); the IDE provides them. JVM
  target 21.
- Errors come back as text with file, line and message. A compile has a time limit (120 s) and can be cancelled.

### 6.3 Apply: the swap

**The queue.** One engine job runs at a time, for all customizations and all sessions. An apply returns a job id
and its state.

- An apply of the same id and the same snapshot hash as a job that is running or just finished attaches to that
  job and gets its result.
- An apply of the same id with a different hash waits behind the running job. At most one waits per id: a newer
  one replaces an older waiting one, whose callers get "replaced by a newer apply".
- Disable and remove are jobs in the same queue.
- `customization_list` shows each customization's last job and its result. That is how Claude collects a result
  after an interrupt without applying again.

**The steps.**

1. **Take a snapshot** (§6.1). From here on the engine works on the copy, so the code that runs is exactly the code
   that was applied, whatever happens to the source folder meanwhile.
2. **Validate, compile and package** (§6.1, §6.2) into a plugin jar. Every extension point has to exist in this IDE
   and allow live loading; if something would need a restart, the result names the element and the IDE's reason.
   Nothing in the IDE has changed yet. A compile error stops here and the running version stays as it is.
3. **Pre-flight (spike finding 1).** Ask the IDE whether swapping in this plugin, and only this plugin, can be done
   without a restart, with the same check the IDE's own installer uses. If any other plugin would be loaded,
   unloaded or changed along with ours, or the IDE already has a restart pending, **do not swap**. Keep the new
   build in the applied store for the next restart, and return "restart needed" with the names of the other
   plugins.
4. **Wait for a quiet IDE.** The swap needs the UI thread with no modal dialog open. The engine first closes
   anything it opened itself for this customization (§7.1). If another dialog is open, it waits up to 10 s and then
   returns "blocked: a dialog is open in the IDE (its title)". Nothing is staged. If the Plugins settings page is
   open, it returns "blocked" at once. An apply works while the IDE is indexing; the checks in step 7 do not need
   the index.
5. **Take the old version out, if one is loaded.**
   - Hide every tool window it contributes, in every open project, and remember which were visible (spike
     finding 2). Close every editor tab whose editor it provides, and remember the files. Close any window whose
     classes it loaded.
   - Uninstall it through the gateway: unload, then delete its jar. If the IDE refuses to unload, keep the new
     build for the next restart and return "restart needed" with the IDE's reason.
6. **Install and load the new build** through the IDE's low-level install call, which copies
   `monet-<hash>.jar` from the applied store into the plugins folder and loads it. Before step 5 the engine
   marks the new build "in flight" in the applied store, and clears the mark when the load succeeded. Then show the
   tool windows and reopen the tabs from step 5.
7. **Verify.**
   - The plugin is loaded (a "true" from the install call is not enough: the engine checks that it is really loaded
     and not disabled) and its declared extensions are present.
   - Collect any exception the IDE attributes to this plugin during load.
   - Whether the old version was freed is checked by the engine itself: it keeps a weak reference to the old
     version's classloader and looks again after 20 s. If it is still in memory, the row's note says so (the IDE's
     own background check may also show its "restart advised" notification). The queue does not wait for it.
     *(Changed after the pre-flight scan, 2026-11-28: the IDE gives no signal we can read for its own check.)*
8. **If the new build fails to load,** the engine removes it and puts the last good build back from the applied
   store, so a mistake does not take away a customization that worked. The report says both: the error, and
   whether the old version is running again.
9. **Report.** One of: loaded · restart needed (with the reason) · blocked (with the reason) · invalid (with the
   refused elements) · compile failed (with errors) · load failed (with the error, and whether the old version came back). A success lists **everything**
   the descriptor registers, by kind: tool windows, actions, settings pages, and also listeners and startup
   activities, which run without anyone clicking. Those are marked "runs on its own".

If Claude's call is cut off while a job runs, the job goes on in the IDE (§7.2).

**When the IDE exits in the middle.** What is on disk decides what the next start sees:

| Exit after | On disk | At the next start |
|---|---|---|
| Step 5, old jar deleted, new not yet copied | No jar; the applied store has the new build marked in flight | The startup check installs and loads it (§6.6), and keeps it on |
| Step 6, during the copy | A cut-off jar, and the in-flight mark | The startup check sees the installed jar differs from the applied one, and replaces it |
| Step 6, copied | The new jar, and maybe the in-flight mark | The IDE loads it as any plugin; the startup check clears the mark |
| A "restart needed" result | The new build in the applied store, marked pending | The startup check installs it before anything else |

### 6.4 Records, disable, enable, remove

Each IDE keeps one **record** per customization it has applied, stored with our plugin's settings on this machine
only (not synced): `wanted` (on or off), the applied snapshot's hash, the IDE branch it was built for, and whether
it was installed the last time the engine looked. One small file per IDE under `~/.monet/state/` lists which
ids that IDE has on, so other IDEs can see it.

| Event | What the engine does |
|---|---|
| Apply | The only path from source to a build. Sets `wanted = on` |
| Disable | Hide its tool windows, uninstall the built plugin. Sets `wanted = off`. The snapshot stays in the applied store |
| Enable | Installs the **applied** snapshot's build again. It never compiles the source. If the source changed since, the row says so and offers Apply |
| Remove | Disable in this IDE, and drop its record and applied store. The source moves to `~/.monet/trash/<id>-<time>/` **(my call)** only when no other IDE has it on; otherwise the result says which IDE still uses it, and an "everywhere" option is required |
| The user disables or uninstalls it on the IDE's Plugins page | **The IDE's state wins.** At the next check the engine sees a customization that was installed and now is not, and sets `wanted = off`. It never switches it back on by itself. The row shows "switched off in Plugins settings" |
| A built plugin with our id prefix and no record | Shown as "unknown customization" with an Uninstall button. Never loaded by the engine on its own |

`customization_list` shows every source folder, and for each one its state in this IDE and which other IDEs have
it on.

### 6.5 Update-source warning (spike finding 3)

The warning comes from the IDE's "plugin update source" feature (`PluginUpdateSourceService`, internal, behind
registry flags, desktop only). In 263.8311.100 its flag `platform.enable.plugin.update.source.feature` is **on by
default**, so the warning shows without anyone switching anything on. *(Checked while building, 2026-11-28.)* It has no "local" source type, only Marketplace or a named custom repository. Our
own plugin, installed from disk, gets the same warning.

After each load, and for our own plugin at startup, the gateway assigns a custom-repository source with our own
made-up host name **(my call)**, but only when the IDE says the feature is switched on. Nothing serves that host,
so no updates are ever found. Whether this silences the warning without starting a different one is tested in step
0b. If it does not hold, the fallback is to leave the warning and document it.

*(2026-12-02)* Our own plugin's update source is now the configured dorka repository (or the canonical
`https://dorkag.com/plugins/monet/updatePlugins.xml` when none is configured), so its updates are found. Customizations keep
the made-up invalid host. See `2026-11-30-dorka-plugin-repository-design.md`, "Monet: its own update source".

### 6.6 Restart and IDE upgrades

- **Normal restart:** the IDE loads installed customizations itself, like any plugin.
- **At startup, in the background,** the engine goes through its records and the applied store:
  - A pending build from a "restart needed" result is installed.
  - `wanted = on`, but the jar is missing or built for another IDE branch: the applied snapshot is rebuilt against
    this IDE and loaded live if the pre-flight allows it. Otherwise the tool window shows "restart to apply".
  - `wanted = on`, installed last time, now missing, same IDE branch: the user removed it in the Plugins page.
    `wanted` becomes off (§6.4).
  - A record whose applied snapshot is missing: the row says "needs Apply". Nothing is compiled from the source.
- **It rebuilds only what was applied.** If the source has changed since, the row says "changed since the last
  apply" and offers Apply; nothing new is compiled without someone asking.
- **Major IDE upgrade.** Our own plugin is pinned to one IDE branch too, so after a major upgrade it does not start
  until a new Monet build for that branch is installed by hand (releases are local only). Until then the IDE
  itself lists every customization as incompatible, once. When the new Monet build runs, the startup check
  rebuilds them from the applied store (carried over with the config folder) and replaces the stale jars. If the
  new IDE's API breaks a customization, it shows as "compile failed" with the errors, and Claude can fix it on
  request.
- No dialogs of ours at startup.

### 6.7 When things go wrong

| Situation | What the user sees | What Claude gets |
|---|---|---|
| Compile error | Nothing changes in the IDE | File, line, message |
| Exception while loading | The last good version is back, or the row says "load failed" if there was none | The exception and its stack, and whether the old version came back |
| Exception later (for example on click) | The IDE's usual error indicator | Returned by the errors tool on request |
| IDE has pending plugin changes | "Restart to apply" in the tool window | "Restart needed" and which plugins are waiting |
| Unload refused | "Restart to apply" | "Restart needed" and the IDE's reason |
| A dialog is open | Nothing | "Blocked" and the dialog's title |
| Old version not freed from memory | The IDE's own "restart advised" notification, and a note on that row | A note in the result |
| Claude's call is cut off during an apply | The apply finishes in the IDE | The result, through `customization_list` or the next apply of the same code |
| The IDE is not running, or the link is off | The connector says so in Claude Code | A plain explanation instead of a result |
| A customization breaks IDE startup | The IDE's own "disable plugin" prompt on the error. Last resort: delete the `monet-*.jar` files from the IDE's plugins folder | — |

The last row is the price of installing customizations as real plugins: we cannot stop one from loading at
startup. The recovery steps go in the README.

---

## 7. What Claude gets

### 7.1 The tools

Claude sees them as `mcp__monet__<name>` (the Claude plugin's name, then the tool's). The names are fixed, so
the skill can name them exactly. Every tool is registered to be offered upfront (`isDeferred: false`), so Claude
sees its description without a tool search.

| Tool (working name) | Does |
|---|---|
| `customization_list` | All customizations: state in this IDE, which other IDEs have it on, source path, what each contributes, and the last job with its result |
| `customization_create` | Creates the source folder with a starter `plugin.xml` and returns its path. An option adds the Compose/Jewel dependency block (§6.2) |
| `customization_apply` | Queues §6.3 and waits for its report |
| `customization_set_enabled` | Disable or enable (§6.4) |
| `customization_remove` | Remove (§6.4) |
| `customization_errors` | Exceptions the IDE attributes to a customization since its last load, and log records written by that customization's own classes. Never log lines of other plugins |
| `ide_trigger` | Opens a tool window, or runs an action, **that a loaded customization contributes**, so Claude can exercise what it made |
| `ide_screenshot` | Saves a PNG of a tool window, settings page or window **that a loaded customization contributes**, and returns the file path |
| `ide_describe_api` | Looks things up in the **running** IDE: an extension point (its interface, whether it allows live loading, who declares it) or a class (its public signatures). Built last (§11) |

- Claude **edits source files with its own file tools**, not through these tools. That gives it normal diffs and
  partial edits. The tools only tell it where the folder is.
- `ide_describe_api`, `ide_trigger` and `ide_screenshot` are **my call**. They are what lets Claude check its own
  work instead of asking the user "did it appear?". They come after the core tools.
- **The checking tools stay inside what Claude made (my call, from the review).** Claude Code can allow a tool only
  as a whole. So a trigger that could run any IDE action, or a screenshot of the whole IDE window, would hand a
  session far more than "customizations" once the user allowed it. Both are limited to what loaded customizations
  contribute; the engine knows that list from the descriptor.
- **How the checking tools work without blocking the IDE (from the reviews).**
  - A settings page is never opened in the Settings dialog, which would wait for a person to close it. The
    screenshot creates the customization's settings panel off screen, paints it into an image, and disposes it.
  - An action is run without waiting for it. If it opens a window whose classes the customization loaded, the
    screenshot finds that window, paints it, and closes it.
  - A tool window is shown and painted.
  - Every image is made by painting the component, never by reading the screen. That keeps other windows out of
    the image and needs no Screen Recording permission on macOS.
  - Screenshots go to `~/.monet/screenshots/`, readable by the user only. The engine keeps the last 20 and
    deletes only files it made itself.
- **How far Claude checks its own work in v1 (my call).** Tool windows, settings pages, actions, windows they open
  and status bar widgets: Claude opens and looks. UI that lives inside an editor or a popup (gutter icons, inlays,
  floating toolbars, editor tabs, Search Everywhere entries, themes): the apply report confirms it was registered,
  and Claude tells the user where to look. Driving the user's editor to show those would move their cursor and
  focus, which is the kind of disturbance this design avoids. It can be added later.
- **One definition, two users (my call).** Each tool's name, description and input format is written once, in
  `claude-plugin/tools.json` (§7.4). The IDE plugin reads it at build time; the connector reads it as it is. A test
  checks that the endpoint serves exactly the tools in that file.

### 7.2 The link between the two halves

**The IDE side**

- Our IDE plugin listens on `127.0.0.1` only, on a port it picks at start. It uses the HTTP server that ships in
  the IDE's Java runtime (`jdk.httpserver`, present in IntelliJ IDEA and RustRover), not the IDE's built-in web
  server **(my call)**: the built-in one brings trust prompts of its own, and a listener of ours keeps the checks
  below in one place. Requests are handled on a small thread pool of our own, never on the UI thread, so one long
  wait does not hold up other requests.
- At start it writes a run file in the private folder: the address and port, a random 32-byte token made for this
  IDE start, the IDE's name, version and build, its process id and start time, our plugin's version, and the open
  project folders. The file is created new with user-only rights in one step, and fails if a file of that name is
  there. When projects are opened or closed, a new file is written beside it and moved over it.
- It removes the file at exit. At start it removes run files of IDEs that are no longer running (process id **and**
  start time), only files whose names match ours, without following links.
- When the link is switched off, or our plugin is unloaded, it stops listening, stops its threads and removes the
  file. The next start gets a new token. Our plugin has to unload cleanly with the link running (§10).

**Rules for every request (from the security review)**

- **The token never travels.** Each request carries a random value, the time and the connector's session id, and a
  signature: HMAC-SHA256 with the token over a "request" label, the method, the path, the random value, the time
  and the hash of the body. Each answer is signed the same way with a "response" label and the request's random
  value. A side that gets a missing or wrong signature stops. So a leftover run file whose port now belongs to some
  other program learns nothing, and its answers are refused.
- Signatures are compared in constant time. A random value is accepted once; a time more than 60 s off is refused.
- A request with an `Origin` header or any `Sec-Fetch-*` header is refused, and so is one whose `Host` is not
  exactly `127.0.0.1:<port>`, so a web page cannot call it.
- Nothing but the link's state is served until the user has allowed the link in the IDE (§8.3). Until then the
  answer is "waiting for approval in the IDE".
- The first request of a session carries both halves' versions (§7.4). If they do not fit, the connector says which
  half is older and what to do about it.
- The connector connects only to a loopback address from a run file, and refuses any file path in an answer whose
  real location (links resolved) is outside the work folder.
- Neither side logs the token or a signature, and error answers never echo request headers.

**Long work is a job**

- Apply and the other slow tools start a job in the IDE (§6.3) and return its id.
- The connector waits with requests of at most 25 seconds each. Claude Code caps one request from a mod at
  30 seconds; in the spike a 40-second call went through as two requests (findings §17).
- If the wait is cut off, for example because the user interrupts Claude, the job goes on in the IDE.
  `customization_list` shows its result, and an apply of the same code attaches to it.

The same parts were tried in the spike against a stand-in server: a token, `Origin` refusal, waiting in short
requests, and a private socket file as an alternative to a port. The socket worked too. Step 1 uses a port, which
works the same on every system. On a machine that several people share, a port is the weaker choice, because every
account can reach it and only the token stands in the way; that matters for remote hosts, and step 2 decides it
(§11).

### 7.3 The Claude Code plugin

| Part | Content |
|---|---|
| Skill | When to use it ("create a button / tool window / settings page… in my IDE"). The loop: list → create → write code → apply → read errors → trigger and screenshot → tell the user where it is. What to do when the link is off |
| Rules page | Use only extension points that allow live loading. Always declare a dependency in `<dependencies>`. Declare tool windows in `plugin.xml`, never register them in code (the engine has to know them to hide them before unload). Give every action group an id. No service overrides. No static state that holds IDE objects. Tie every listener to a disposable. Threading rules. How to store settings. Which extension points need a language that some IDEs lack |
| Recipes | One per kind of UI: the `plugin.xml` snippet and the Kotlin class. Compose/Jewel is one of them |
| Connector | The mod: finds the IDE, links to it, gives Claude the tools, offers "Install and connect" |
| Connect command | Shows the link's state on request, lets the user pick an IDE when several run, and starts "Install and connect" |

**How the connector behaves**

- **It finds the IDE by itself.** It reads the run files and picks the IDE that has the session's folder open. With
  several candidates it takes the one started last and says which; the connect command switches. It also notes
  every 2026.3 IDE it sees running (from the IDE's own discovery file) in the private folder, so an install into
  that IDE later works while it is closed (§8.2).
- **It tells "not installed" from "link off".** A running IDE with no run file of ours is offered "Install and
  connect" only if our plugin is not in its plugins folder. If it is there, the connector says "the IDE plugin is
  installed; switch the link on in the IDE, or restart it to finish the install".
- **It offers, once per session, to open the work folder to Claude.** Claude Code asks before Claude touches files
  outside the session's own folders, and customization source is outside them. When a session first works on a
  customization, the connector asks whether to add `~/.monet/` to that session. Whether a mod can add the
  folder itself is tested in step 0b; if it cannot, the connector tells the user to type `/add-dir ~/.monet`.
  It adds this one folder only, for the session only. The mod itself writes no settings file; Claude Code's own
  add-dir prompt may offer to remember the folder, which is the user's choice (findings §18.16).
- **It is quiet when all is well.** No row. One short notice the first time a session links.
- **It offers, once.** When a 2026.3 IDE is running without our plugin, one row appears above the prompt:

  ```
  Monet · IntelliJ IDEA 2026.3.1 is running without the IDE plugin   [ Install and connect ]  [ Not now ]
  ```

  "Not now" is remembered for that IDE version. The offer does not come back on its own.
- **It asks at the moment of need.** When Claude calls a tool while the link is off, the tool's answer says why, and
  the same offer is put to the user.
- **It never depends on the row being seen.** In the spike the row took a moment to appear. Everything the row
  offers is also reachable through the connect command.
- **Buttons only start work.** A hook's own work has to finish within 10 seconds, so the install runs in the
  background and the row shows progress (findings §17).
- **It answers its tools only after Claude Code's permission check** (the `tool.run` event, never `tool.call`), so
  the user's allow, ask and deny rules hold for every call. That event exists from Claude Code 2.1.326, and the
  manifest's `network` field (which declares `127.0.0.1` and is shown by `claude plugin validate`, but does not
  enforce anything) from 2.1.328, which is therefore the oldest version the plugin works with; the connector
  checks it at session start and says so on an older one. Every hook that guards or answers a call has a fallback
  that refuses, so a hook that throws never lets a call through.
- **It refuses Claude's file tools in the private folder** with a `tool.call` guard on Read, Write, Edit,
  NotebookEdit, Grep and Glob, comparing the real location of `file_path`, `path` or `notebook_path` (links
  resolved; NotebookEdit's field is `notebook_path`, findings §18.12). It cannot
  refuse a shell command (§5, §8.5).
- **Where nothing can be drawn** (`claude -p`, the Agent SDK), the tools still work and answer in text. Every
  question is wrapped so that, where questions cannot be asked, the connector answers with the text of the offer
  instead.
- **Where mods do not run** (§3), the skill says plainly that this plugin cannot work there (§2, non-goals).

- No `.mcp.json` and no settings hooks.
- **Why a Claude Code plugin and not the IDE's own skill channel.** The IDE has an extension point for handing
  skills to agents, but it reaches only sessions the IDE's Air plugin starts, and it blocks skill ids that are not
  on a built-in list (findings §15). A Claude Code plugin installed for the user reaches every session, including
  the ones the IDE starts; the spike ran in one. Check the IDE channel again on each new IDE version.
- **Recipes are tests (my call).** The test suite compiles every recipe against the target IDE and loads and
  unloads it, inside `./gradlew check` (§10). A recipe that no longer works fails the build, which is how we find
  out what a new IDE version broke.

### 7.4 The Claude half in this repo, and versions (from the review)

```
claude-plugin/                     what ships (copied into the IDE plugin's zip)
    .claude-plugin/plugin.json     name "monet", version kept equal to gradle.properties, network hosts
    .claude-plugin/types/          the mods API types Claude Code 2.1.332 generated (not shipped)
    hooks/hooks.json               points at the mod
    hooks/register.tsx             the mod: thin; wires events to the logic below
    hooks/register.test.tsx        mod tests for `claude plugin test` (not shipped)
    hooks/lib/*.ts                 the logic, plain TypeScript with no JSX and no Claude Code imports
    skills/monet/SKILL.md      skill, rules page, recipes
    tools.json                     the one tool definition file, with a protocol number
connector/                         development only, never shipped
    package.json, package-lock.json, tsconfig.json   TypeScript pinned for type checks; no runtime packages
    tests/*.spec.ts                tests of hooks/lib (node --test), outside the folder `claude plugin test` reads
    contract/*.json                recorded request/answer pairs both halves are tested against
```

- **Versions.** Both halves carry one version number, the `version` in `gradle.properties`; `plugin.json`
  carries the same number, and the build fails if they differ. `tools.json` carries a separate whole-number **protocol**. The halves fit when the protocol is
  equal. On a mismatch the connector says which half is older and the one action that fixes it: "install the newer
  IDE plugin from disk" or "click Update Claude plugin in <IDE>".
- **Packaging.** The IDE plugin's zip carries a copy of `claude-plugin/` in its own `claude-plugin/` folder,
  outside `lib/`. Setup (§8.1) copies it to the private folder.
- **Not shipped:** the generated types, the mod tests and everything in `connector/`.
- **Development.** `claude --plugin-dir claude-plugin` loads the connector from the repo, against an IDE started
  with `./gradlew runIde`.
- Whether a mod's `register.tsx` may import sibling `.ts` files when Claude Code loads it is tested in step 0b. If
  it cannot, the build joins them into one file.

---

## 8. Setup, the tool window, trust

### 8.1 Starting from the IDE

Shown the first time, and reachable later from the tool window. Each step shows its state:

1. **Claude Code found.** Looks for the `claude` command in the usual install places and on the PATH, accepts only
   an absolute path outside any project folder, and shows the path and its version. The path can be set by hand.
2. **Install the Claude plugin.** The bundled plugin is copied to a stable place in the private folder, registered
   as a local marketplace, and installed with the `claude plugin` commands at user scope. The exact commands are
   shown before they run, and their output is shown if they fail. They run as a list of arguments (no shell), with
   the private folder as the working folder, and fixed plugin and marketplace names. Claude Code asks nothing on its
   side for this kind of install, so this click is the consent.
3. **Allow the link** (§8.3).

Claude Code reads a local-marketplace plugin straight from that folder, so the folder must not live inside our IDE
plugin's own install directory, which the IDE replaces on update, and not in the work folder, which Claude may
edit. A Claude Code session that is already running picks up a change after `/reload-plugins`; setup says so.

**One copy, several IDEs (from the review).** IntelliJ IDEA and RustRover may carry different versions of our
plugin, and both point at the one copy in the private folder. At each start our IDE plugin compares versions:

- Its bundled copy is **newer**: a notification offers "Update Claude plugin". It never updates by itself
  **(decided: one click, never silent)**.
- **The same** version, but the files differ: it offers "Repair".
- **Older**: it leaves the copy alone and says "the Claude plugin is newer than this IDE plugin".

There is no step for the IDE's MCP server any more: the connector does not use it.

### 8.2 Starting from Claude Code

The user has the Claude plugin and no IDE plugin. The connector offers "Install and connect" (§7.3).

1. **The question says what will happen:** which IDE, where the plugin is taken from (full path, size and SHA-256),
   which folder it goes into, and that the IDE has to be restarted to finish. The IDE shows no consent dialog of its
   own for a plugin that appears on disk, so this is the only place to ask (findings §14).
2. **On yes, while the plugin is unpublished:**
   - Get the IDE plugin. In v1 it comes from this machine only **(decided: "local only for now")**: copied from an
     IDE that is already linked, or from a locally built zip whose path the user set once in the Claude plugin's
     options, at user scope only (an option set by a project is ignored). Nothing is downloaded. The Claude plugin
     never carries the zip itself.
   - Check that it is our plugin (its descriptor's id) and that it fits the IDE's build.
   - Unpack into a staging folder **beside** the IDE's plugins folder, readable by the user only. The connector
     lists the zip first and refuses absolute paths, `..` and link entries; after unpacking it walks the staging
     folder again. Not inside the plugins folder, where the IDE would take a half-unpacked folder for a plugin, and
     not in the system's temp folder.
   - The plugins folder's path comes from the IDE's own discovery file, checked against its process, or for a
     closed IDE from what the connector recorded while that IDE was running (§7.3). Never from guessing by product
     name. A closed IDE the connector never saw running is not offered.
   - Stop if the target folder already exists or is a link.
   - Copying and unpacking are done by the system's own programs, called by their full paths with `--` before path
     arguments, with an explicit time limit of up to 10 minutes.
   - Rename the staging folder into the plugins folder.
   - Say "Installed. Restart IntelliJ IDEA to finish." **The connector never restarts the IDE.** A restart ends
     every Claude session the IDE hosts.
3. **On yes, once the plugin is on Marketplace:** hand the IDE its install link. The IDE shows its own dialog, and
   after one click loads the plugin with no restart.
4. **After the IDE is back,** our IDE plugin asks to allow the link (§8.3). The connector sees the IDE and says
   "connected".

Rules:

- **First install only, whether the IDE is running or closed.** The connector never replaces an installed copy.
- **Updates are done by hand in v1:** Settings → Plugins → Install Plugin from Disk, which needs a restart when it
  replaces an installed version. When the halves' versions do not fit, the connector says so and says which half
  is older (§7.4).
- **A second IDE is the common case.** When one IDE is already linked, the connector offers to copy the plugin
  from that IDE's plugins folder into the other one. On this machine that is how RustRover gets the plugin once
  IntelliJ IDEA has it.
- **If placing the files fails,** it falls back to opening the IDE's Plugins page and telling the user which zip to
  pick.
- **Our IDE plugin must itself load without a restart** when the IDE installs it (step 3, and the fallback). See
  §11, steps 0 and 0b.

**Where the releases live: JetBrains Marketplace (decided 2026-11-29).** The IDE plugin is published on Marketplace,
and the IDE installs and updates it itself. See `2026-11-29-marketplace-release-and-ci-design.md`. *(Until
2026-11-29: "local only for now (decided)". The three choices were a public GitHub repo, a private one, and no
hosting at all.)*

*(2026-12-02)* Superseded: the IDE plugin is released through dorka's custom plugin repository, not Marketplace (the
Marketplace listing was deleted). See `2026-11-30-dorka-plugin-repository-design.md`.

**For the day the plugin is published** *(superseded for the IDE plugin on 2026-11-29: the IDE installs Marketplace
plugins itself, so no download, checksum or unpacking code is needed for it)*, these rules had been settled:

- The zip is downloaded from the releases, and the IDE's normal update check finds new versions through an update
  file next to them.
- It is checked against a checksum that is written into the released Claude plugin. The expected checksum never
  comes from the network, from an environment variable or from the session's folder. The file that was checked is
  the file that gets unpacked.
- The Claude plugin copy that ships inside the IDE plugin never downloads: it cannot carry the checksum of the zip
  it sits in. It installs into a second IDE by copying, as above.
- The local zip path is removed from the released connector. It exists for development only.

### 8.3 Allowing the link

Our IDE plugin serves nothing but the link's state until the user allows it **in the IDE**:

- One question on first run: "Allow Claude Code to create customizations in this IDE? Code that Claude writes will
  run inside the IDE." **Allow** / **Not now**.
- The answer is stored per IDE, on this machine only (it is not synced to other machines), and can be changed at
  any time in the tool window.
- Until it is allowed, the connector's row says "Waiting for you to allow the link in IntelliJ IDEA".
- **Each new Claude Code session that links** is shown as a short notification, and listed in the tool window with
  when it was last seen. "Reset the link" there makes a new token, which cuts off every session until the
  connector reads the new run file. If the link was ever used without the user's say, this is where they would see
  it.

This is the counterpart of the approval page in another plugin's sign-in: Claude Code asks, and the other side
says yes. It is a record of the user's consent, not a lock: anything that can write to the user's IDE settings
could also write this answer (§8.5).

### 8.4 Customizations tool window

One tool window, built with Compose/Jewel **(my call)**. A tool window rather than a settings page, because these
are live things the user wants to glance at and toggle.

```
Customizations          Claude Code: linked · allowed [change]        [Set up Claude Code]  [Refresh]
───────────────────────────────────────────────────────────────────────────────────────────────────
●  Health Panel        tool window, settings page        Loaded               [on ]  [···]
●  TODO gutter icons   gutter icon · runs on its own     Loaded               [on ]  [···]
◐  Branch badge        status bar widget                 Restart to apply     [on ]  [···]
✕  Jira quick search   Search Everywhere entry           Compile failed       [on ]  [···]
○  Old experiment      tool window                       Disabled             [off]  [···]
───────────────────────────────────────────────────────────────────────────────────────────────────
 2 customizations need a restart                                                     [Restart IDE]
```

- The `···` menu: Open source folder · Show running code · Show last errors · Rebuild · Remove.
- A row whose source was edited after the last apply says "Changed since the last apply" and offers Apply.
- "Runs on its own" marks a customization that registers listeners or startup work (§6.3 step 9).
- A header action **Disable all customizations**, beside the link switch. Switching the link off does not unload
  customizations; this does.
- The bottom bar appears only when something needs a restart.
- Empty state: one line on what this is, and the setup button.

### 8.5 Trust

Customization code runs inside the IDE with the same rights as any plugin, and the connector runs inside Claude
Code with the user's rights. So the user has to be able to see and stop everything **(my call for all of the
following)**:

- **The link is closed until the user allows it in the IDE,** and one switch closes it again. Closing it stops new
  changes; "Disable all customizations" stops the ones that run.
- **The endpoint answers only to this user on this machine:** loopback only, signed requests with a token in a file
  only the user can read, no requests from web pages, and answers that are signed too (§7.2).
- **What Claude may edit is kept apart** from the token, the connector's own code and the applied store (§5).
- **Claude Code's own permission prompt is the approval step** for each tool call. The IDE does not ask a second
  time. Because a tool can only be allowed as a whole, no tool reaches beyond customizations (§7.1).
- **What runs is what was applied.** The engine compiles a snapshot, and never compiles changed source by itself
  (§6.3, §6.6). The jar holds only what our compiler produced (§6.1).
- **Every load shows a notification in the IDE:** "Claude loaded 'Health Panel' (tool window, settings page)", with
  **Show code** and **Disable**. "Show code" opens the snapshot that is running. Listeners and startup work are
  named in it as "runs on its own".
- **Everything is listed** in the tool window with its source, and on the IDE's Plugins page. A customization
  cannot hide itself from the Plugins page (§6.1).
- **The engine loads only from its own folders,** only plugins with its own id prefix, and never changes other
  plugins.
- **Extension points that open the IDE to the network or to outside commands are refused** (§6.1).
- **The connector asks before it installs anything,** never restarts the IDE, and never installs or updates on its
  own. It reaches only the work folder, the private folder, the IDE's own discovery file, and, during an install
  the user approved, the IDE's plugins folder and the plugin's source on this machine (a linked IDE's copy, or the
  locally built zip the user pointed it at). It makes no network requests except to the IDE on this machine.
- **What the connector can touch is listed** in the Claude plugin's README. `claude plugin validate` prints the
  mods API calls the connector makes and the hosts it declares (`127.0.0.1` only); a test checks that the README
  matches.

**What this does not protect against, said plainly:**

- **Another program running as the same user.** It could already drop a plugin into the IDE or change the IDE's
  settings without us. Nothing here stops that.
- **Claude's shell.** Claude Code runs read-only commands like `cat` without asking. A session whose shell may run
  `curl` as well can read the token and call the endpoint directly, past Claude Code's per-tool rules. What the
  endpoint itself refuses still holds: the link must be allowed, the checking tools reach only customizations, and
  only applied snapshots run.
- **A session the user has given both rights:** to edit the work folder and to call apply. Getting Claude's code
  into the IDE is what this product is for; there is no sandbox (§2).
- **The IDE's own update and import checks** ask Marketplace about installed plugin ids. Ours carry no words the
  user chose (§6.1).

---

## 9. The platform gateway (internal IDE calls)

Every internal or unstable IDE call sits behind one interface in one package. Nothing else in our code calls them.

| Need | IDE call (2026.3, branch 263) |
|---|---|
| Read a plugin descriptor from a jar | `loadDescriptor(...)` in `com.intellij.ide.plugins` |
| Why a plugin cannot load or unload live (a reason, not yes/no) | `DynamicPlugins.validateCanLoadWithoutRestart`, `validateCanUnloadWithoutRestart` |
| Pre-flight: would this swap change anything else | `DynamicPlugins.checkCanReconfigureWithoutRestart` with only our plugin added and the old build removed, plus `InstalledPluginsState.isRestartRequired` as a quick first check. This is what the IDE's own installer does |
| Install and load; uninstall; stage for restart | `PluginInstaller.installAndLoadDynamicPlugin(Path, descriptor)`, `uninstallDynamicPlugin`, `installAfterRestart`. Not `installFromDisk`, which is the Plugins page's dialog path |
| Is it really loaded, is it disabled | `PluginManagerCore` and `PluginEnabler` |
| The compile classpath of a descriptor | `PluginManagerCore.getPluginSet()`: each module's and plugin's jars |
| Extension points: do they exist, do they allow live loading, their interface | The extension area's extension point objects |
| Exceptions that belong to a customization | The IDE's error message pool and its "which plugin threw this" lookup |
| Whether the old classloader was freed | A weak reference to the old classloader, checked again after 20 s (§6.3 step 7) |
| Update source | `PluginUpdateSourceService`, only when it reports the feature as switched on |

- Load and unload run on the UI thread; the gateway is the only place that knows that, and it never blocks the UI
  thread waiting for something else.
- Our plugin pins its own supported IDE range to the branch it was tested on. A new major IDE version means: bump
  the compiler, run the gateway tests and the recipe tests, then widen the range.
- This is also what Marketplace's checker would flag if the plugin is ever published. LivePlugin is published while
  using a test-only call, which shows it is tolerated in practice, but that is not a promise (findings §10).
- The next IDE branch (271) already changes this area: it adds a lock around plugin changes and a reason-returning
  check. That is why these calls stay behind the gateway.

The Claude side has the same kind of seam: the connector depends on Claude Code's mods API, which is new. Its
calls to that API sit in `register.tsx`, the logic in `lib/` does not touch it, and the plugin states the oldest
Claude Code version it works with.

---

## 10. Testing

### 10.1 The gate (from the test review)

Three tiers. A change is done when its tier passes.

| Tier | Command | Runs | Required |
|---|---|---|---|
| **(a) Every change, also in CI** | `./gradlew check --no-scan` | Unit tests, light platform tests, endpoint tests, contract tests, and the connector's `node --test` and type check | Always |
| **(b) The real IDE** | `./gradlew uiTest --no-scan` (IDE Starter, its own source set and task, as in JirAI; not part of `check`) | The IDE Starter rows below | Before merging a change to the engine, the gateway or the recipes, and before every IDE bump. Local or self-hosted runner |
| **(c) The real Claude Code** | `claude plugin validate claude-plugin`, `claude plugin test claude-plugin`, and the by-hand checklist | The mod as Claude Code loads it | Before merging a change to the connector |

Each module that has tests declares the platform test framework and JUnit itself. Test counts are read from the
test result files, not from "BUILD SUCCESSFUL".

### 10.2 What each level covers

| Level | What |
|---|---|
| Unit tests, with a fake gateway (tier a) | Descriptor allowlist and rewriting, every refused element; ids and the hashed plugin id; the snapshot copy (links, hard links, pipes, limits, refused resource files) and its hash; the queue (attach, replace a waiting job, disable during apply); every apply branch: restart needed, blocked, compile failed, load failed with and without a last good build; the record transitions of §6.4; the startup check of §6.6, including "changed since the last apply" and "needs Apply"; the crash points of §6.3; classpath selection; report text including "runs on its own"; compile time limit and cancel; finding `claude` and the exact `claude plugin` argument lists (a fake `claude` that records its arguments) |
| Light platform tests (tier a) | The real gateway calls, the way the platform's own `DynamicPluginsTest` does them: read a built jar's descriptor; the reason a non-dynamic extension point gives; install and load into the test sandbox, uninstall; install while the old version is still loaded returns false; a disabled id; pending-change pre-flight set up for real (a disabled-but-loaded plugin, a staged install). Every recipe that is not a tool window: compile → load → extension present → unload → classloader collected. A recipe that throws while loading puts the last good build back. Notifications are checked with the platform's notification test listener |
| Compiler tests (tier a) | Compile sample sources, including Compose, against the target IDE; errors carry file and line; code that uses an undeclared optional module fails to compile. The compiler is found in the prepared test sandbox, not on the test classpath, and cannot be loaded through our plugin's classloader |
| Endpoint tests (tier a) | Signatures both ways, a wrong or missing one, a reused random value, a stale time; `Origin`, `Sec-Fetch-*` and wrong `Host` refused; nothing but the link's state before the link is allowed; the version exchange; a job that outlives a cut-off wait and is picked up through `customization_list`; the run file's rights, create-new, the move on project change, the stale-file sweep, removal when the link is switched off; the checking tools refuse anything a customization did not contribute; the served tools equal `tools.json` |
| Contract tests (tier a) | `connector/contract/*.json` holds request/answer pairs for every tool, the signature with a fixed token and random value, a version mismatch, and a job wait that is cut off and picked up. The Kotlin endpoint tests replay them against the real server; the connector tests use the same files as the IDE's answers |
| Connector tests (tier a, `node --test`) | The logic in `hooks/lib/`: picking the IDE from run files; "not installed" versus "link off"; the offer and "Not now"; a tool call while the link is off; waiting in short requests; the oldest Claude Code version check; path guards with `..`, a link and a different letter case, through resolved paths; the install plan as a pure function (discovery file, recorded closed IDE, wrong build, not our plugin, target exists, target is a link, already installed, full program paths). One case runs the plan for real against a temporary plugins folder, with a real link and a pre-created target, and checks the rights |
| In a real IDE (IDE Starter, tier b) | For each tool window recipe: leave its tool window visible (once restored from the saved layout after a restart), apply a changed version, remove; pass only if the IDE's log has no "still referenced" line and no "restart advised" notification, and our own verdict agrees. A version with hide-before-unload switched off must fail this test. Install our own built zip into a running IDE that does not have it, and pass only if it loads with no restart; then link, apply once, unload our plugin, and check the port is closed, the run file gone, no compiler process left and our classloader freed. Restart cases: two applied customizations survive a restart with no rebuild and no dialog; edited source after a restart still runs the applied snapshot and says "changed since the last apply"; a build with an old branch is rebuilt at startup; one switched off in the Plugins page stays off. The update-source fix leaves no "missing update source" notice. The same compiler test and one Compose recipe in RustRover |
| By hand (tier c) | A written checklist in `docs/`, with expected results, recorded per release: setup from the IDE; "Install and connect" into a closed RustRover; a Claude Code prompt to a visible tool window in about 10 s; an interrupt during an apply, then pick-up; the link switched off; the README list compared with `claude plugin validate` |

---

## 11. Order of work

**Step 0: prepare the repo.**

- Retarget to IntelliJ IDEA 2026.3.1. Our own build keeps Kotlin 2.4.0 and its matching RPC plugin: the rule
  "at least the IDE's Kotlin" (§3) is for the **bundled** compiler only, and JirAI builds for 2026.3 with Kotlin
  2.3.20. Remove the stray `application` plugin.
- Delete the chat sample. Remove **both** Java and Kotlin dependencies from the backend module: the
  `intellij.java.frontback.psi` module line and the `org.jetbrains.kotlin` plugin line in its descriptor, and both
  `bundledPlugin` calls in its build file. Remove the Marketplace error reporter (the plugin is not published).
  Keep the content modules optional.
- Keep the `shared` / `frontend` / `backend` layout (§5.1). Step 1 runs as one process (`splitMode = false`).
- Add Compose/Jewel to the frontend module, for the tool window.
- Add the bundled compiler: its own Gradle configuration, pinned to one version (2.4.21) in the version catalog
  and kept out of `implementation`, packed into `compiler/` beside `lib/` in the plugin zip. A test unpacks the
  built zip and fails if any compiler jar is under `lib/`.
- Add the test tiers of §10.1: per-module test setup, the `uiTest` source set and task, the `node --test` and type
  check tasks under `check`, and Node in CI.
- Add the `claude-plugin/` skeleton (§7.4) and its packaging into the zip.
- Keep **our own plugin** loadable without a restart: no `require-restart="true"` (the AZD and JirAI plugins set
  it; this one must not), only extension points that allow live loading, no components.

**Step 0b: throwaway proofs** (in the session scratch folder, never in the repo; the result goes into the findings
file). Each one can change the design, so they come first.

1. **Placing files into a closed RustRover** (§8.2), then starting it: the plugin loads.
2. **Mods on this machine:** start `claude` once with network access, then record whether mods run. Generate the
   real mods API types for 2.1.332 by loading a test mod with `--plugin-dir` in an interactive session, and check
   every call the connector needs against them. Find out whether a mod can add a folder to the session, whether
   `register.tsx` may import sibling `.ts` files, and whether HMAC-SHA256 is available to a mod (Web Crypto or a
   mods API call); if not, the connector carries a small HMAC-SHA256 of its own.

The proofs about the IDE's own calls are the **first tests of step 1, item 1**, kept in the repo: replacing an
installed customization live (install, then apply twice, also while the old classloader is still held, also with a
disabled id), and a light test loading a Compose customization with the classloader check. If replacing an
installed plugin cannot be done live, stop and rewrite §6.1 to load customizations from our own folder instead.

**Step 1: desktop.** Planned in two parts. The first part ends with Claude Code changing a live IDE end to end.

Part 1:

1. Gateway, compiler runner, snapshot and descriptor rules, the queue and apply pipeline, records and the applied
   store.
2. The local endpoint, the link rules, `tools.json` and the contract files, and the core tools: list, create,
   apply, enable/disable, remove, errors.
3. The Claude Code plugin, first half: the connector linking to an IDE that already has our plugin, and the tools
   reaching Claude.
4. The startup check and upgrade handling (§6.6), with the IDE Starter restart cases.

Part 2:

5. Checking tools: trigger, screenshot, then describe API.
6. The Claude Code plugin, second half: skill, rules, recipes, with the recipe tests.
7. Setup in both directions: the IDE installing the Claude plugin, and "Install and connect" from Claude Code, with
   the Starter test of our own zip's live install.
8. The customizations tool window.

**Step 2: remote development.** This part is **provisional** and starts with its own spike, like the one that
settled the desktop design **(my call on the order; "both" is decided)**.

What we know:

- In remote development the IDE is two processes. The **backend** (remote machine) has the project. The **client**
  (laptop) has the windows.
- Claude Code runs next to the backend, so the connector and the link work there as on desktop. A Desktop SSH
  session runs mods only if they are installed on the remote machine.
- A plugin that is not split runs on the backend. The IDE ships a layer that shows such a plugin's Swing tool
  windows and dialogs in the client (`com.jetbrains.rdserver.lux` and `BackendToolWindow*` in
  `intellij.platform.backend.split.jar`). So some step 1 customizations may already appear and work in remote
  development with no extra work. **Not tested.** Which kinds of UI come through is unknown; Compose content,
  themes and floating editor toolbars are the doubtful ones. How responsive they feel is unknown too.
- The full IDE install also contains the client's jars, so the backend can compile client-side code.
- The needed extension points are declared in the client too (findings §11).
- Screenshots of backend components (§7.1) may not paint on a backend with no windows. The spike checks it.

That gives two possible levels:

1. **Appears and works.** Load the unchanged customization on the backend only and rely on the IDE's own layer.
2. **Native in the client.** Load client-side code in the client process (the design below).

The spike goes in that order **(my call)**. First it loads unchanged step 1 customizations on the backend in a
remote session and records, for each kind of UI, whether it appears, works and feels acceptable. Level 2 is then
built only for the kinds that fail. Jonathan decides how far to go after seeing that result.

Intended design for level 2:

- Everything Claude touches stays on the backend: the endpoint, source folder, compiler, Claude Code setup.
- One built plugin per customization, loaded in **both** processes. Inside it, code is split into a client module
  and a backend module, the same way this repo is split. Each process loads only its part. On desktop both load
  in the one process.
- The backend publishes the wanted set of customizations over RPC. The client fetches each built plugin, loads it
  with the same loader, and reports back. An apply result then covers both sides.
- A customization whose two halves talk to each other needs the RPC and serialization compiler plugins added to
  our bundled compiler.

For level 2 the spike has to answer: does live loading behave the same in the client process; can a plugin with
client and backend modules be loaded live in both; does compiling client code on the backend work; does the RPC
compiler plugin work with our standalone compiler. It also has to answer how our own split plugin reaches the
client when it was installed from the Claude side. Jonathan sees the result before step 2 is built, and this
section is confirmed or rewritten then.

Two rules are fixed now, whatever the spike finds **(my call, from the review)**:

- **The laptop decides what the laptop runs.** In level 2 the remote side would send built code to the client on
  the user's own machine. The client loads nothing that was built on a backend unless the user allowed it on the
  client, for that host, and that answer is stored on the client. Level 1, where nothing runs on the client, is
  the default.
- **A shared host gets a private socket, not a port.** On a machine that several people use, every account can
  reach a loopback port. The step 2 spike decides how remote hosts listen; the private socket file from the mod
  spike is the candidate.

Customizations made in step 1 use the single-module shape the spike proved. They keep working on desktop.
Recipes get a split variant in step 2.

---

## 12. Left to the builder

- Exact tool parameters and result formats, within `tools.json`.
- The wire format of the endpoint beyond the signature rules of §7.2.
- Package names inside the modules of §5.1.
- The settings storage format and the exact layout under `~/.monet/` and the applied store.
- How the compile classpath walks the plugin set (the rule is fixed in §6.2).
- How exceptions are attributed to a customization (the IDE calls are named in §9).
- The exact `claude plugin` commands, checked against the installed CLI (the rules are fixed in §8.1).
- How the connector picks among several running IDEs beyond "has this folder open, started last".
- How the user sets the path of a locally built zip (a user-scope plugin option), and how the connector says that
  none is set.
- The wording and number of recipes beyond one per kind of UI.

Not for v1, and not the builder's to settle now: the release layout for publishing (how the zip, its checksum and
the Claude plugin's pinned version are produced together). §8.2 fixes the rules it has to follow.

## 13. Open risks

| Risk | Plan |
|---|---|
| Replacing an installed customization live was never run | The first gateway tests (§11); if it fails, load from our own folder instead |
| JetBrains changes the internal load calls (271 already does) | The gateway and its tests; a pinned IDE range |
| Claude Code changes the mods API | The connector's calls sit in `register.tsx`; a stated oldest Claude Code version (2.1.328) |
| Mods are switched off on a machine, including this one by a saved rollout switch | Not supported in v1 (§2). Step 0b records the state here. The IDE's MCP server could carry the tools later, with its own approval step in the IDE |
| A mod may not be able to add the work folder to a session | Step 0b; the fallback is telling the user to type `/add-dir` |
| With no hosting, updates of the IDE plugin are by hand, and a major IDE upgrade leaves everything off until a new build is installed | Accepted for personal use (§6.6, §8.2); the IDE's update check comes with publishing |
| The tool-window leak is an IDE bug and may have relatives (editor tabs, popups) | Close editor tabs and windows too (§6.3); the IDE Starter test with a negative control |
| The update-source fix (§6.5) is unverified | A Starter test in step 1, item 1; fall back to documenting the warning |
| The file install was read from the IDE's code, not run | Step 0b, before anything is built |
| The connector's row took a moment to appear in the spike; cause unknown. One press in the spike ran past the 10 s limit for no clear reason | Nothing depends on the row alone (§7.3); presses only start work |
| Several sessions open at once each run the connector | It reads one small folder at start and checks again only while it waits for something |
| Claude's shell can read the token | Said plainly (§8.5); the endpoint's own rules are the limit |
| Windows and Linux: plugin folders, unpacking and the IDE's files were read from code only | Untested in v1; the IDE's own discovery file gives exact paths on every system |
| The private-folder rules (0700 folders, 0600 files) use Unix file permissions, so the engine does not start on Windows in v1 | Known limit, accepted 2026-11-28 after the pre-flight scan: the engine says so plainly on Windows. A Windows path (owner-only ACLs) comes in part 2 |
| Remote development has unknowns | The step 2 spike, before any step 2 code |
| A customization breaks IDE startup | Documented recovery (§6.7) |
| Plugin zip grows by the size of a Kotlin compiler (about 60–70 MB) | Accepted for personal use; a download-on-first-use option can come with publishing |

## 14. Review rulings, round 1 (2026-11-27)

Six reviews ran on the second version: IntelliJ Platform calls (against the 263.8311 sources and the 2026.3.1
install), Claude Code mods (against Claude Code 2.1.332 and its docs), security, architecture and edge cases, test
strategy, and an independent pass by agy. About 85 findings; the main ones were checked against the cited sources
by hand. Most overlapped. What changed:

**Accepted**

- The swap path was never run, and the evidence says the Plugins-page path forces a restart. Now: uninstall fully,
  install fresh through the low-level call, prove it first, keep the last good build to put back (§3, §6.3, §9,
  §11).
- Applied snapshots lived in a deletable cache. Now in an applied store in the IDE's config folder (§5, §6.1).
- "The IDE's state wins", "enable is apply" and the startup rebuild contradicted each other. Now one record per
  customization with a transition table (§6.4, §6.6).
- The job model was undefined. Now one queue with attach and replace rules, results through `customization_list`
  (§6.3).
- Open dialogs, including the Settings dialog the checking tools would open, could block an apply forever. Now a
  bounded wait, "blocked", and checking tools that never open a modal (§6.3, §7.1).
- Module placement, the Claude half's place in the repo, build mechanics of the bundled compiler, and the two
  halves' versions were left open. Now §5.1, §7.4, §11 step 0.
- Several IDEs sharing one source folder: remove, list and trash were undefined. Now per-IDE state files and
  "remove everywhere" (§6.4).
- The descriptor could carry a second descriptor, includes, precompiled classes, or fields that hide the plugin
  or change other plugins. Now an allowlist, refused resource files and a read-back check of the jar (§6.1).
- Copying the source could follow links, hang on a pipe, or act on a linked parent folder. Now a copy that
  follows nothing, with limits, and checked folders (§5, §6.1).
- The token was sent on every request. Now signed requests and signed answers; the token never travels (§7.2).
- Claude's shell can read the token: said plainly instead of claiming the folder split prevents it (§5, §8.5).
- Customization code that runs with no click, and extension points that open the IDE to the network, were not
  shown or were allowed. Now named in reports and refused (§6.1, §6.3, §8.5).
- The compile classpath was every IDE jar, so compile errors were not trustworthy. Now what the descriptor
  declares (§6.2). The platform dependency is added when missing, so customizations load in every IDE (§3, §6.1).
- The pre-flight was a hand-made check. Now the IDE's own reconfiguration check (§9).
- A major upgrade cannot rebuild anything until a new Monet build is installed, and customization ids would
  be sent to Marketplace. Said plainly; ids are hashed (§6.1, §6.6).
- The mods API facts: tools are answered in `tool.run`, offered upfront, file tools refused with a named guard,
  questions wrapped for `claude -p`, big files through system programs with a time limit, the full list of places
  mods do not run (§3, §7.3). The spike's 11-line types file is not the real API; step 0b generates it.
- Adding the work folder from a mod is not verified. Now a step 0b proof with a fallback (§3, §7.3).
- The connector could not tell "not installed" from "link off", and had no plugins folder for a closed IDE. Now
  both handled (§7.3, §8.2).
- The run file's project list went stale. Now rewritten on project changes (§7.2).
- "Repair" could downgrade the shared Claude plugin copy. Now compared by version (§8.1).
- Install hardening: our own unpack checks, user-scope zip path only, the zip's id checked, full program paths
  (§8.2). `claude` resolved to an absolute path (§8.1).
- Screenshots by painting, never by reading the screen (§7.1). Error logs limited to the customization's own
  classes (§7.1). A notification for each new session, and a way to reset the link (§8.3).
- `jdk.httpserver` needs its own thread pool and must stop when our plugin unloads (§7.2).
- The strict until-build attribute, and the fixed Compose dependency block (§6.1, §6.2).
- Testing had no gate. Now three tiers, light platform tests inside `check`, contract tests shared by both halves,
  `node --test` for the connector, Starter tests that cannot pass by accident, restart cases and RustRover (§10).
- The real-world proofs were scheduled late. Now step 0b (§11).
- Part 1 and part 2 of step 1, so the first plan ends with a working loop (§11).

**Rejected**

- *Cut either install source (linked IDE or local zip) (architecture).* Both are needed: the first IDE on this
  machine can only get the plugin from a local zip, and the second is the common case.
- *Cut `ide_describe_api` (architecture).* Kept, but built last; it matters most in RustRover, which has no
  platform sources plugin.
- *Do not listen until the link is allowed (agy).* The connector must be able to say "waiting for approval in the
  IDE"; the endpoint serves only the link's state until then.
- *Bump our own build's Kotlin to 2.4.10 or newer (architecture, agy).* Not needed: the version rule is for the
  bundled compiler. JirAI builds for 2026.3 with Kotlin 2.3.20, and the RPC compiler plugin is only published for
  the Kotlin versions we already use.
- *Keep the token in the macOS Keychain (security).* The shell can still reach it through the user's own session;
  not worth it for v1.
- *Load customizations from our own folder to avoid the IDE's incompatibility notice on upgrade (agy).* Only if
  the first gateway test fails (§11).

**Changed after the plan review (same day)**

- The IDE's install call copies the jar itself, so §6.3 step 6 and its crash table now speak of an "in flight" mark
  and a cut-off copy, not a temporary file.
- The oldest Claude Code version is 2.1.328 (the manifest's `network` field), and every guarding hook refuses when
  it fails (§7.3).
- The connector's development tooling and its tests live in `connector/`, outside the shipped `claude-plugin/`
  folder (§7.4).
