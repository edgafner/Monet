# Research material

Background for the design in `docs/superpowers/specs/2026-11-27-live-ide-customizations-design.md`.

These files are dated records and use the project's working name, **AIntelliJ**. It was renamed to **Monet** on
2026-11-28 (spec §1); read `AIntelliJ` here as Monet, and `com.gafner.AIntelliJ` as `com.gafner.monet`.

| Path | What it is |
|---|---|
| `2026-11-25-live-ide-ui-findings.md` | **Start here.** All findings: §1 to §17 (research and spikes) and §18 (step 0b and part 1 proofs, §18.1 to §18.23, the last one the real-IDE Starter tests). The design refers to them as "findings §N" |
| `2026-11-27-install-research/` | Raw results of five read-only research threads about installing the IDE plugin from the Claude Code side. Summarized in findings §14 to §16. Only `claude-plugin-capabilities.md` was re-checked by a second agent; the other four were not, and the main facts were re-checked by hand |
| `spikes/2026-11-26-mini-plugin-loader/` | The first throwaway test: compile a tiny plugin with a standalone Kotlin compiler and load it live. Results in findings §13 |
| `spikes/2026-11-27-mod-connector/` | The second throwaway test: a Claude Code mod that shows "Install and connect" and forwards tools to a stand-in server. Results in findings §17 |

## About the two spike folders

- They hold **throwaway test code, kept as evidence and as a reference.** It is not product code. Do not build
  on it and do not move it into the source tree.
- Every file has a `.txt` suffix on purpose, so the IDE, Gradle and the inspections never treat it as source.
- Nothing from either test is installed or running. The test mod was deleted from Claude Code and the stand-in
  server was stopped.

**Mini-plugin loader (IntelliJ IDEA 2026.3.1)**

- `build.sh.txt` has the exact compiler command line and classpath that worked.
- `plugin.xml.txt` has the dependency block that makes Compose and Jewel resolve.
- `results.log.txt` is the timeline of every load and unload; `leak-analysis.txt` is the reference chain that kept
  an unloaded plugin in memory.
- The test was driven from inside the IDE through the `run_inspection_kts` MCP tool. That harness was for the test
  only and is not part of the design.

**Mod connector (Claude Code 2.1.332)**

- `register.tsx.txt` is the whole mod: the row above the prompt, the question, three tools and their forwarding.
  Two things in it are known to be wrong for a real connector and are fixed in the design: the button press waits
  for the user's answer (a press has 10 seconds), and the token is sent before the other side proved itself.
- `fake_ide.py.txt` is the stand-in for the IDE plugin's local endpoint.
- To load a mod while developing: `claude --plugin-dir <folder>`, with the files laid out as
  `.claude-plugin/plugin.json`, `hooks/hooks.json`, `hooks/register.tsx` and `types/index.d.ts`.
