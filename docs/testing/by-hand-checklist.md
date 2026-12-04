# Monet part 1: by-hand checklist (tier c)

Tiers a and b (`./gradlew check verifyTestCounts -Ptier=a ...` and `./gradlew uiTest uiTestRustRover verifyTestCounts -Ptier=b ...`)
run without a person. These eight checks need one: they click **Allow** in an IDE and talk to a real Claude Code session.
Run them on the branch `feature/live-customizations-part1`, in a sandbox IDE, never in the IDE you work in.

**Status of every step: PENDING (by hand, Jonathan).** Write the result and the date into the "Result" line of each step.

## Setup

1. In a terminal at the repository root: `./gradlew runIde --no-scan`. It starts a sandbox IntelliJ IDEA 2026.3.1 with the
   Monet plugin (its own config and plugins folders; your IDE is untouched). Leave it open.
2. In a second terminal, in any folder: `claude --plugin-dir <repo>/claude-plugin`.
   Claude Code must be 2.1.328 or newer (`claude --version`).
3. This run writes to your real `~/.monet` (`customizations/`, `trash/`, and the private run/state folders); nothing else is touched.

## A. The link: "linked" after Allow

**Do:** in Claude Code type `/monet`.
**Expect, before Allow:** `/monet` prints `Monet · <reason>` (which IDE it picked), a numbered line `1. IntelliJ IDEA <version> (pid <n>)`
and the line `Monet: Waiting for you to allow the link in IntelliJ IDEA.` The sandbox IDE shows a **notification** (title "Claude Code",
sticky, not a dialog) with the text "Allow Claude Code to create customizations in this IDE? Code that Claude writes will run
inside the IDE." and two buttons, **Allow** and **Not now**.
**Do:** click **Allow** in that notification, then type `/monet` again.
**Expect:** the last line is `Monet: linked to IntelliJ IDEA <version>.` (for example "IntelliJ IDEA 2026.3.1"). The sandbox IDE
may show a second notification, "Claude Code session linked (...)". Then ask Claude "call customization_list": it answers with an
empty list (no customization yet).
**Result:** PENDING (by hand, Jonathan)

## B. Claude builds a tool window; it shows up within about 10 s

**Do:** tell Claude: "create a tool window with a button that shows the current branch". If Claude Code asks about
`/add-dir ~/.monet`, answer yes. Allow each `mcp__monet__*` tool call when asked.
**Expect:** Claude calls `customization_create`, writes Kotlin and `plugin.xml` under the returned folder, calls
`customization_apply`. Within about 10 s of Claude's last message the sandbox IDE shows a new tool window (open a project
first: File, Open, any git folder). Clicking its button shows the current Git branch of that project. `customization_list`
shows the customization with `state` "loaded" and a last-job report whose message starts `loaded: <name>`. The shown name in Settings, Plugins is "Customization: <name>".
**Result:** PENDING (by hand, Jonathan)

## C. Interrupt during an apply: the result is still reachable

**Do:** ask Claude to change the button label and apply again; press Esc in Claude Code while the apply is running (while the
tool call shows as running).
**Expect:** Claude Code stops waiting, the IDE finishes the apply on its own. Ask Claude "call customization_list": the
customization shows the new state (loaded) with the last job's report, and the tool window has the new label.
**Result:** PENDING (by hand, Jonathan)

## D. Link not available: the connector says so

The checked path in part 1 is **quitting the sandbox IDE**. Switching the link off by disabling the Monet plugin in Settings,
Plugins is unverified in part 1: try it only as an optional extra and note what you saw.

**Do:** quit the sandbox IDE (File, Exit), then in Claude Code ask Claude to call `customization_list`, and type `/monet`.
**Expect:** the call does not hang and never prints a token. The answer is one of two texts, depending on whether the IDE removed its
run file on exit: `Monet: no IntelliJ IDEA or RustRover 2026.3 with the Monet IDE plugin is running. Start the IDE, then try again;
run /monet to see the link.` (run file gone, the normal clean exit), or `IDE not reachable or refused: no running IDE answered
(1 tried). Run /monet to see the link.` (a run file was left behind, for example after a kill). `/monet` shows the same
no-IDE line, or the stale IDE listed with the not-reachable line.
**Then:** start `./gradlew runIde --no-scan` again; `/monet` returns to `Monet: linked to IntelliJ IDEA <version>.` (the Allow
notification may come again after a restart: click **Allow**).
**Optional:** with the sandbox IDE running, disable the Monet plugin in Settings, Plugins and repeat the call; write down the text you got
(unverified in part 1).
**Result:** PENDING (by hand, Jonathan)

## E. Restart the sandbox IDE: the tool window is back

**Do:** quit the sandbox IDE and start `./gradlew runIde --no-scan` again (same sandbox, so the applied store is kept).
**Expect:** after startup the customization's tool window is available again (the startup reconcile reinstalls it from
`<IDE config>/monet/applied/`), without Claude Code being involved. `customization_list` shows it with `state` "loaded" (the startup report
reads `loaded: <name>; the IDE loaded it at startup`). If the link asks again, click **Allow** first.
**Result:** PENDING (by hand, Jonathan)

## F. Remove: gone, source in the trash

**Do:** tell Claude: "remove that customization".
**Expect:** the tool window disappears without a restart; the plugin no longer appears in Settings, Plugins;
`customization_list` no longer lists it; Claude's answer is a report text `removed: removed from this IDE; the source moved to
<~/.monet/trash/<id>-<time>>`; the source folder is under `~/.monet/trash/` (not deleted) and
`~/.monet/customizations/<id>` is gone; no "restart advised" or "didn't unload fully" notification.
**Result:** PENDING (by hand, Jonathan)

## G. The README's lists match `claude plugin validate`

**Do:** from the repository root: `claude plugin validate claude-plugin`. Compare its list of Mods API calls and of hosts with
the "Mods API calls" and "Hosts" sections of `claude-plugin/README.md`.
**Expect:** the lists are identical, and validate reports no errors. (`./gradlew connectorTest` also checks this against
`connector/validate-snapshot.txt`; this step checks the live CLI.)
**Result:** PENDING (by hand, Jonathan) - the automatic part is recorded in `.superpowers/sdd/2026-11-27-live-ide-customizations-part1/task-24-report.md`.

## H. A tool window with no stated purpose gets a shipped icon

**Do:** tell Claude: "create a tool window". Answer its question "a placeholder, or for a specific job?" with "a placeholder".
**Expect:** the new tool window's stripe button shows the palette icon (`AllIcons.Toolwindows.ToolWindowPalette`), not the
generic one. Ask Claude to make it a tool window for Git branches: it picks a fitting shipped icon, and the stripe shows it.
**Result:** PENDING (by hand, Jonathan)

## Cleanup

Quit the sandbox IDE. Remove `~/.monet/trash/*` and `~/.monet/customizations/*` from this run if you do not want them. Nothing was
installed into your own IDE.
