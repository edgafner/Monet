# Monet for Claude Code

The Claude half of Monet. It lets Claude build small customizations of a running IntelliJ IDEA or RustRover 2026.3 and load
them live, with no restart. It talks to the Monet IDE plugin over a signed link on this machine. It needs Claude Code
2.1.328 or newer, and says so on an older one.

## Install

In Claude Code 2.1.328 or newer:

```
/plugin marketplace add edgafner/Monet
/plugin install monet@monet
```

From a shell, the same in one step: `claude plugin install monet --marketplace edgafner/Monet`.

The Monet IDE plugin is installed separately, from dorkag.com's plugin repository:

1. In the IDE: Settings → Plugins → ⚙ → Manage Plugin Repositories → add
   `https://dorkag.com/plugins/monet/updatePlugins.xml`.
2. On the Marketplace tab, search for "Monet" and install it.
3. Accept the IDE's notice about third-party plugins.

Updates arrive through the IDE's normal plugin updates.

## What it gives Claude

- **The tools of `tools.json`**, listed as `mcp__monet__<name>`: `customization_list`, `customization_create`,
  `customization_apply`, `customization_set_enabled`, `customization_remove` and `customization_errors`. They are registered
  with their schema in the prompt (`isDeferred: false`) and answered only in `tool.run`, after Claude Code's own permission
  check, so your allow, ask and deny rules hold for every call.
- **The `customization-icons` skill**: when a customization gets a tool window, an action or another icon, Claude picks one
  of the icons IntelliJ ships (with https://intellij-icons.jetbrains.design/) instead of drawing one, and asks once whether a
  tool window with no stated purpose is a placeholder or for a specific job.
- **`/monet`**: the link's state, the IDEs it found (best first, and why), and `/monet <number>` to use another IDE when
  several are running.

## What the connector touches

- **The IDE on this machine, only at `127.0.0.1`**, at the port in the IDE's run file. Every request is signed, and an answer
  without a valid signature is refused ("IDE not reachable or refused") and never acted on or sent again.
- **The private folder** (`~/Library/Application Support/Monet` on macOS, `$XDG_DATA_HOME/monet` or
  `~/.local/share/monet` on Linux, `%APPDATA%\Monet` on Windows): it reads the run files in `run/`. It writes nothing there.
- **The work folder** `~/.monet`: it reads nothing there itself. It checks that every file path in an IDE answer really lies
  inside it (links followed), and refuses the answer otherwise. Once per session, when the session first works on a
  customization, it starts Claude Code's own `/add-dir ~/.monet` when the turn ends; Claude Code then asks you. Before that it
  asks Claude Code's permission check (`$.tool.check`) whether a Read under `~/.monet` is already allowed, and offers nothing
  when it is. Where the offer cannot run or you said no, a tool answer says "type `/add-dir ~/.monet`". Claude Code's question
  may offer to remember the folder: that choice is yours.
- **Its own files**: `tools.json` and `.claude-plugin/plugin.json`, for the tools and the versions.
- **The system's name** from Claude Code (`$.session.machine()`); only when that gives nothing, **one program**, `uname -s`
  (with `APPDATA` as the sign of Windows when that fails too).
- **Environment variables it reads**: `HOME`, `USERPROFILE`, `APPDATA`, `XDG_DATA_HOME`. It sets none.
- **Nothing else**: it writes no file, no settings file, and makes no request except to the IDE on this machine. This version
  does not install anything; "Install and connect" comes later.

It also refuses Claude's file tools (Read, Write, Edit, NotebookEdit, Grep, Glob) in the private folder, which holds the
link's token: a `tool.call` guard compares the real location of `file_path`, `path` and `notebook_path` (links resolved, and
for a file not there yet, its nearest existing folder). A path whose location cannot be told is refused too. Glob's `pattern`
is not judged, only its `path`: a pattern that climbs out of the folder Glob searches (`../…`) is not caught. Where the system
or the home folder cannot be told, the guard refuses only paths in every place the private folder can be (each system's form
under the home folder, `%APPDATA%\Monet`, `$XDG_DATA_HOME/monet`, or any path shaped like one of them) and lets every other
path through. It cannot refuse a shell command: a session whose shell may run any command can read the token, as any program
of yours can.

### How each hook refuses when it fails

| Hook | What it does | When it fails |
|---|---|---|
| `session.start` | reads the Claude Code version, registers the tools (none below 2.1.326, which has no `tool.run`), then `/monet` | each step on its own; a failure skips that step |
| `tool.call` on the six file tools | the private-folder guard, registered before the tools are served | `.catch` → refuses unless the call had already gone on (`next.called`) |
| `tool.run` on `/^mcp__monet__/` | answers our tools over the link; a name it did not register (a server of yours named `monet`) is passed on | `.catch` → `{ deny: 'Monet connector error' }` |
| `turn.complete` | starts `/add-dir ~/.monet` once, after the turn | never throws; the tools then say "type `/add-dir ~/.monet`" |
| `classic.DirectoryAdded` | notes that the work folder was added | only watches; its `.catch` passes the event on |
| `command.run` on `monet` | answers `/monet` | `.catch` → a short "failed, try again" text |

## Mods API calls

`claude plugin validate claude-plugin` lists the calls the mod makes; `connector/validate-snapshot.txt` keeps that output,
and `connector/tests/readme.spec.ts` fails when this list differs from it.

- `$.clock.now`
- `$.clock.sleep`
- `$.command.register`
- `$.command.run`
- `$.env.get`
- `$.fs.exists`
- `$.fs.list`
- `$.fs.read`
- `$.fs.stat`
- `$.http.fetch`
- `$.process.run`
- `$.session.cwd`
- `$.session.id`
- `$.session.machine`
- `$.session.version`
- `$.tool.check`
- `$.tool.register`
- `$.ui.toast`

## Hosts

- `127.0.0.1`

`network.hosts` in `plugin.json` declares this host, and `claude plugin validate` shows it. It does not enforce anything:
what keeps the connector on this machine is its own check, before anything is signed, that the run file names a loopback
address.

## When things go wrong

| Situation | What to do |
|---|---|
| "no IntelliJ IDEA or RustRover 2026.3 with the Monet IDE plugin is running" | Start the IDE, then try again; `/monet` shows the link. |
| "Waiting for you to allow the link" | Click **Allow** in the IDE's link question. |
| "the IDE plugin is older …" / "the Claude plugin is older …" | Do the one thing the text says: install the newer IDE plugin from disk, or click **Update Claude plugin** in the IDE and run `/reload-plugins`. |
| "IDE not reachable or refused" | The IDE stopped, or its run file is stale. Restart the IDE; `/monet` shows which IDE is used. |
| A call was cut off during an apply | The apply goes on in the IDE. Call `customization_list` for its result. |
| A customization breaks IDE startup | Take the IDE's own "disable plugin" offer on the error. Last resort: quit the IDE and delete the `monet-*.jar` files from its plugins folder (`~/Library/Application Support/JetBrains/<product><version>/plugins` on macOS, `~/.local/share/JetBrains/<product><version>` on Linux, `%APPDATA%\JetBrains\<product><version>\plugins` on Windows), then start it again. |

## Development

- `claude --plugin-dir claude-plugin` loads the connector from this repo, against an IDE started with `./gradlew runIde`.
- `claude plugin test claude-plugin` runs `hooks/register.test.tsx` (the mod's wiring); `./gradlew connectorTest` runs the
  tests of `hooks/lib` (the logic).
- After a change to the mod, refresh the snapshot:
  `claude plugin validate claude-plugin 2>&1 | sed "s#$PWD#<repo>#g" > connector/validate-snapshot.txt`, run from the
  repository root, and keep the lists above equal to it.
