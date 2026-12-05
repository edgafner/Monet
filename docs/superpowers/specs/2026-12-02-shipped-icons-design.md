# Shipped icons for customizations: design (short)

Date: 2026-12-02. Status: approved by Jonathan on 2026-12-03; revised the same day after the platform, plan and agy reviews.

## Intent

When Claude builds a tool window or an icon button, it gives it a real IntelliJ icon instead of the IDE's generic one or an
icon it draws itself. The icons come from the ones IntelliJ ships (`AllIcons` and the bundled plugins' icon classes), so
sizes, the light and dark variants and the New UI colors are always right. Claude chooses them with the IntelliJ Platform
Icons site, https://intellij-icons.jetbrains.design/.

## Goals

- A tool window or action that Claude builds has a fitting shipped icon.
- When the request says nothing about what a tool window is for, Claude asks once: a placeholder, or a specific job? For a
  job it picks a fitting icon; for a placeholder it uses the fixed placeholder icon.
- Claude can never apply an icon reference that the running IDE does not have.

## Non-goals

- No drawn SVGs by default. A customization may still ship its own SVG under `resources/` (allowed today); the guidance says
  to prefer shipped icons.
- No new Monet tool (no `icon_search`; that was approach 2).
- No icon picker UI.

## Approaches

1. **Guidance plus a check on Apply** (picked by Jonathan): guidance in the Monet Claude plugin, and Apply refuses an icon
   reference the IDE cannot load. Small; same guarantee as 2.
2. A new `icon_search` tool that lists the icon classes of the running IDE. Exact, but a new tool on both sides.
3. Guidance only. Smallest, but a typo or another IDE's icon fails silently into the generic icon.

## Design

### Guidance (Claude plugin)

A skill in the Monet Claude plugin, `claude-plugin/skills/customization-icons/SKILL.md`, used whenever Claude gives a
customization a tool window, an action, a group or another icon. It says:

- Before building a tool window whose purpose the request does not state, ask once: "a placeholder, or for a specific job?"
- Find icons in the site's data file, https://intellij-icons.jetbrains.design/data.json (about 3 MB, a JSON list of icon
  sets; each icon has `name`, `section`, `sizes`, `dark` and `java`). Download it once with `curl` and search it with a
  short script; never read it whole. Prefer the `AllIcons` set; another set only when its plugin is declared in
  `<dependencies>`. Many sets belong to other IDEs (Rider, MPS, PhpStorm…).
- Reference icons by code, never by copying files: `icon="AllIcons.Toolwindows.ToolWindowChanges"` in `plugin.xml`,
  `AllIcons.Vcs.Branch` in Kotlin. An icon class outside `AllIcons` is written with its full class name
  (`com.intellij.vcs.git.icons.GitIcons.Worktree`); the short `FooIcons.X` form works only for classes in the package `icons`.
  A tool window takes a tool window icon (in `AllIcons.Toolwindows`, the `ToolWindow*` fields); an action or button takes a
  16×16 icon. In the New UI the stripe uses an icon's `@20x20` variant where one ships (every `AllIcons.Toolwindows` icon
  checked has one) and scales the icon otherwise. The site's `java` value with `@20x20` is a file variant, not a reference:
  drop the suffix.
- Placeholders: tool window `AllIcons.Toolwindows.ToolWindowPalette` (a palette: fits Monet); action or button
  `AllIcons.Nodes.Plugin`.
- Apply reports an icon this IDE cannot load; fix the reference and apply again.

### The check on Apply (IDE plugin)

- `DescriptorRules.apply` collects every `icon` attribute of `<toolWindow>` (and any other extension element), `<action>`
  and `<group>` and checks each with a new `DescriptorContext` member, `iconExists`, which the apply pipeline answers.
- A reference that does not load is refused: `refused: icon "<ref>" on <element id> is not an icon of this IDE; use an
  AllIcons reference from https://intellij-icons.jetbrains.design/`. Apply returns INVALID, as for every descriptor problem.
- The two kinds of reference are told apart with the platform's own rule (`isReflectivePath` in 263's
  `ImageDataByPathLoader.kt`): reflective when it does not start with `/`, does not end with `.svg`, and contains `Icons.` or
  starts with `AllIcons.` or `Badge.`. Everything else is a path, with or without a leading `/`.
  - A reflective reference must load through the public `IconLoader.findIcon` with the core class loader or the class loader
    of a declared plugin or declared module (the gateway finds those as `compileClasspath` does). A missing class or field
    gives null there, never a placeholder.
  - A path must be, exactly (case-sensitive), the jar name of a file of the customization's own `resources/` (`resources/<p>`
    is packed as `<p>`). A platform resource path such as `/toolwindows/x.svg` is refused on purpose: use its `AllIcons` name.
- Only a new Apply checks icons (the builder's call). Rechecking a stored build and rebuilding it after an IDE update do not:
  a vanished icon then shows as the IDE's generic one instead of taking a working customization out.
- Kotlin references such as `AllIcons.Vcs.Branch` need no check: the compiler already refuses one that does not exist.

### Tool description

`customization_create` in `tools.json` gets one sentence: icons come from the IDE's shipped icons; see the skill. The prompt
audit's rule holds: no rule repeated in two places.

## Tests (for the plan)

- `DescriptorRulesTest`: a known icon passes; an unknown one is refused with the text above; icons on `<action>`, `<group>`
  and `<toolWindow>` are all checked; a resource path passes only when the file is in the snapshot.
- Gateway: `AllIcons.Toolwindows.ToolWindowPalette` and `AllIcons.Nodes.Plugin` exist in 263 (a light test in the IDE
  test fixture); `AllIcons.Nope.Nope` does not.
- Connector: the skill file exists in the plugin, and the README lists it.

## Left to the builder

- Which plugin or module icon class the gateway test uses (one enabled in the test IDE but not on the core class loader).
- The skill's wording, within the points above.
