---
name: customization-icons
description: Use whenever a Monet customization gets a tool window, an action, a group, a button or any other icon. Picks a shipped IntelliJ icon instead of drawing one, and says how to reference it so Apply accepts it.
---

# Icons for customizations

Give every tool window and action a real icon that IntelliJ ships (`AllIcons`, or a bundled plugin's icon class). Shipped
icons have the right sizes, light and dark variants and New UI colors. Do not draw an SVG unless the user asks for their own.

## 1. Ask once when the purpose is unknown

Before building a tool window whose purpose the request does not state, ask once: "a placeholder, or for a specific job?"
For a job, pick an icon that fits it (step 2). For a placeholder, use the placeholder icon (step 4).

## 2. Find the icon

The IntelliJ Platform Icons site, https://intellij-icons.jetbrains.design/, has its data in
https://intellij-icons.jetbrains.design/data.json (about 3 MB: a JSON list of icon sets; each set has `set` and `icons`, and
each icon has `name`, `section`, `sizes`, `dark` and `java`). Download it once and search it with a short script; never read
it whole:

```bash
curl -sS -o "${TMPDIR:-/tmp}/intellij-icons.json" https://intellij-icons.jetbrains.design/data.json
python3 -I - "${TMPDIR:-/tmp}/intellij-icons.json" branch <<'PY' | head -40
import json, sys
words = [w.lower() for w in sys.argv[2:]]
for s in sorted(json.load(open(sys.argv[1])), key=lambda s: s["set"] != "AllIcons"):
    for i in s["icons"]:
        if i["section"].startswith("expui"):
            continue  # New UI variants: the IDE swaps them in for the classic icon by itself
        if all(w in f'{i["name"]} {i["section"]}'.lower() for w in words):
            print(s["set"], i["name"], i["section"], i["sizes"], i.get("java") or "-")
PY
```

Prefer the `AllIcons` set. Use another set only when its plugin is declared in `<dependencies>`; many sets belong to other
IDEs (Rider, MPS, PhpStorm…) and do not exist in this one.

## 3. Reference it by code

Never copy icon files. Write the reference:

- In `plugin.xml`: `icon="AllIcons.Toolwindows.ToolWindowChanges"`. In Kotlin: `AllIcons.Vcs.Branch`.
- An `AllIcons` icon's reference is its `java` value. The site's `java` value with a suffix such as `@20x20` names a file
  variant, not a reference: drop the suffix. When Apply refuses the name without it, try the underscore form
  (`AllIcons.Diff.AddComment@14x14` is `AllIcons.Diff.AddComment_14x14`). Skip the `expui` sections (the search does): many
  of their `java` values name no field, and the New UI uses those icons in place of the classic ones by itself.
- Other sets have no `java` value. Their reference is the icon class's full name, a dot, and the `name` with a capital first
  letter: Git's `worktree` is `com.intellij.vcs.git.icons.GitIcons.Worktree` (with `<plugin id="Git4Idea"/>` declared). The
  short `FooIcons.X` form works only for classes in the package `icons`. When you do not know the class's package, use an
  `AllIcons` icon.
- A tool window takes a tool window icon (in `AllIcons.Toolwindows`, the `ToolWindow*` fields). An action or a button takes
  a 16×16 icon. In the New UI the tool window stripe uses an icon's `@20x20` variant where one ships, and scales the icon
  otherwise; you never write that variant yourself.
- The user's own SVG goes under `resources/` in the customization's folder and is referenced by its path there:
  `resources/icons/x.svg` is `icon="/icons/x.svg"`.

## 4. Placeholders

- Tool window: `AllIcons.Toolwindows.ToolWindowPalette`.
- Action or button: `AllIcons.Nodes.Plugin`.

## 5. When Apply refuses an icon

`customization_apply` answers INVALID with `refused: icon "<ref>" on <element> is not an icon of this IDE` when this IDE
cannot load a reference, and with `refused: icon "<ref>" on <element> names no file of this customization's resources/ folder`
when a path names no packed file. Fix the reference (step 2 or 3) or the path, and apply again.
