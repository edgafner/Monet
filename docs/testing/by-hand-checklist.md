# Monet part 1: by-hand checklist (tier c)

Tiers a and b (`./gradlew check verifyTestCounts -Ptier=a ...` and `./gradlew uiTest uiTestRustRover verifyTestCounts -Ptier=b ...`)
run without a person. These seven checks need one: they click **Allow** in an IDE and talk to a real Claude Code session.
Run them on the branch `feature/live-customizations-part1`, in a sandbox IDE, never in the IDE you work in.

**Status of every step: PENDING (by hand, Jonathan).** Write the result and the date into the "Result" line of each step.

## Setup

1. In a terminal at the repository root: `./gradlew runIde --no-scan`. It starts a sandbox IntelliJ IDEA 2026.3.1 with the
   Monet plugin (its own config and plugins folders; your IDE is untouched). Leave it open.
2. In a second terminal, in any folder: `claude --plugin-dir ~/IdeaProjects/edgafner/AIntelliJ/claude-plugin`.
   Claude Code must be 2.1.328 or newer (`claude --version`).
3. Do not use `~/.monet` content you care about: this run creates `~/.monet/customizations/...` and `~/.monet/trash/...`.

## A. The link: "linked · allowed" after Allow

**Do:** in Claude Code type `/monet`.
**Expect, before Allow:** the sandbox IDE shows a question ("Allow Claude Code to customize this IDE?") and `/monet` says it is
waiting for you to allow the link.
**Do:** click **Allow** in the sandbox IDE, then `/monet` again.
**Expect:** the line shows "linked · allowed", names the sandbox IDE, and the tools `customization_list`,
`customization_create`, `customization_apply`, `customization_set_enabled`, `customization_remove` and `customization_errors`
are available (ask Claude "call customization_list"; it answers with an empty list).
**Result:** PENDING (by hand, Jonathan)

## B. Claude builds a tool window; it shows up within about 10 s

**Do:** tell Claude: "create a tool window with a button that shows the current branch". If Claude Code asks about
`/add-dir ~/.monet`, answer yes. Allow each `mcp__monet__*` tool call when asked.
**Expect:** Claude calls `customization_create`, writes Kotlin and `plugin.xml` under the returned folder, calls
`customization_apply`. Within about 10 s of Claude's last message the sandbox IDE shows a new tool window (open a project
first: File, Open, any git folder). Clicking its button shows the current Git branch of that project. `customization_list`
shows the customization as "loaded". The shown name in Settings, Plugins is "Customization: <name>".
**Result:** PENDING (by hand, Jonathan)

## C. Interrupt during an apply: the result is still reachable

**Do:** ask Claude to change the button label and apply again; press Esc in Claude Code while the apply is running (while the
tool call shows as running).
**Expect:** Claude Code stops waiting, the IDE finishes the apply on its own. Ask Claude "call customization_list": the
customization shows the new state (loaded) with the last job's report, and the tool window has the new label.
**Result:** PENDING (by hand, Jonathan)

## D. Link switched off: the connector says so

**Do:** in the sandbox IDE switch the link off (Settings, Plugins, switch off "Monet", or quit the sandbox IDE with
File, Exit), then in Claude Code ask Claude to call `customization_list`.
**Expect:** the tool answers that the IDE is not reachable or refused (text like "IDE not reachable or refused" /
"no IntelliJ IDEA or RustRover 2026.3 with the Monet IDE plugin is running"), and `/monet` says the same. It never hangs and
never prints a token. Switch the plugin back on (or restart `runIde`) afterwards; `/monet` returns to "linked · allowed" (the
Allow question may come again after a restart: click it).
**Result:** PENDING (by hand, Jonathan)

## E. Restart the sandbox IDE: the tool window is back

**Do:** quit the sandbox IDE and start `./gradlew runIde --no-scan` again (same sandbox, so the applied store is kept).
**Expect:** after startup the customization's tool window is available again (the startup reconcile reinstalls it from
`<IDE config>/monet/applied/`), without Claude Code being involved. `customization_list` shows it as "loaded".
**Result:** PENDING (by hand, Jonathan)

## F. Remove: gone, source in the trash

**Do:** tell Claude: "remove that customization".
**Expect:** the tool window disappears without a restart; the plugin no longer appears in Settings, Plugins;
`customization_list` no longer lists it; its source folder is under `~/.monet/trash/` (not deleted) and
`~/.monet/customizations/<id>` is gone; no "restart advised" notification.
**Result:** PENDING (by hand, Jonathan)

## G. The README's lists match `claude plugin validate`

**Do:** from the repository root: `claude plugin validate claude-plugin`. Compare its list of Mods API calls and of hosts with
the "Mods API calls" and "Hosts" sections of `claude-plugin/README.md`.
**Expect:** the lists are identical, and validate reports no errors. (`./gradlew connectorTest` also checks this against
`connector/validate-snapshot.txt`; this step checks the live CLI.)
**Result:** PENDING (by hand, Jonathan) - the automatic part is recorded in `.superpowers/sdd/2026-11-27-live-ide-customizations-part1/task-24-report.md`.

## Cleanup

Quit the sandbox IDE. Remove `~/.monet/trash/*` and `~/.monet/customizations/*` from this run if you do not want them. Nothing was
installed into your own IDE.
