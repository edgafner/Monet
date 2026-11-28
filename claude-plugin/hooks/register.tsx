// The Monet mod (spec §7.3): wiring only. It registers the tools of tools.json and answers them in `tool.run` (after Claude
// Code's permission check), refuses Claude's file tools in the private folder with a `tool.call` guard, offers the work folder
// to the session once, and serves `/monet`. The logic lives in lib/ and is tested there (connector/tests); `Io` is built here
// from literal `$` calls. Every gating hook refuses when it fails.
import type { EngineInterface, Register } from 'claude-code'
import { MIN_CLAUDE_VERSION, TOOL_RUN_SINCE, claudeVersionAtLeast, claudeVersionOk } from './lib/claudeVersion.ts'
import { candidatePrivateRoots, guardTarget, guardedPaths, inAnyPrivateRoot, osForUnknown, type GuardKnown } from './lib/guard.ts'
import type { Io } from './lib/io.ts'
import { Link, LinkError, NOT_REACHABLE, checkVersions } from './lib/link.ts'
import { isInPrivateFolder, isInside, judgedLocation, osFamily, privateRoot, workRoot, type OsFamily } from './lib/paths.ts'
import { ideLabel, pickIde, readRunFiles, type RunInfo } from './lib/runfiles.ts'
import { linkOffText } from './lib/texts.ts'
import { callTool } from './lib/wait.ts'

/**
 * How long one tool call follows its job: the compile limit (120 s) plus the quiet-IDE wait (10 s) and the load. A job still
 * running then goes on in the IDE, and the answer says to call customization_list for its result.
 */
const CALL_DEADLINE_MS = 150_000

/** The keys of a `tool.run` input that are the engine's, not the tool's (the IDE refuses unknown fields). */
const RESERVED = new Set(['tool', 'tool_use_id', 'agentId', 'requestMeta', 'consent'])

const ADD_DIR_TEXT = 'Monet: Claude Code asks before each change under ~/.monet. To add that folder to this session, type `/add-dir ~/.monet`.'

type Machine = { os: OsFamily; home: string; privateRoot: string; workRoot: string }

/** The OS or the home folder cannot be told: the tools say so; the guard falls back to every place the private folder can be. */
class UnknownMachine extends Error {}
type Ours = { protocol: number; pluginVersion: string }
type Outcome = { ok: boolean; text: string }

// One session's state. The module's variables start over at a reload, and session.start resets them.
let machine: Machine | undefined
/**
 * Our tools by the full name `$.tool.register` answered, to their tools.json name. The `tool.run` matcher is the regex
 * `/^mcp__monet__/` (Global Constraints), which a person's own MCP server named `monet` would match too: a call whose name is not
 * in this map is passed on untouched.
 */
let ourTools = new Map<string, string>()
let ours: Ours | undefined
let claudeVersion = ''
let interactive = true
/** The IDE (`pid:startedAt`) whose versions fit this session; checked again after it stops answering. */
let linkedKey: string | undefined
/** The IDE picked with `/monet <n>`. */
let pickedKey: string | undefined
let toldLinked = false
/** The work-folder offer (spec §7.3, findings §18.16): once per session, started from turn.complete. */
let addDir: 'not-yet' | 'wanted' | 'asked' | 'added' | 'not-added' = 'not-yet'
let addDirHintGiven = false

function resetSession(isInteractive: boolean): void {
  machine = undefined
  ourTools = new Map()
  ours = undefined
  claudeVersion = ''
  interactive = isInteractive
  linkedKey = undefined
  pickedKey = undefined
  toldLinked = false
  addDir = 'not-yet'
  addDirHintGiven = false
}

function ioOf($: EngineInterface): Io {
  return {
    readText: (p) => $.fs.read(p),
    list: async (dir) => (await $.fs.list(dir)).map((x) => ({ name: x.name, kind: x.kind, isLink: x.isLink })),
    exists: (p) => $.fs.exists(p),
    fetch: async (url, init) => {
      const r = await $.http.fetch(url, { method: init.method, headers: init.headers, body: init.body })
      return { status: r.status, headers: r.headers, text: r.text }
    },
    now: () => $.clock.now(),
    sleep: (ms, signal) => $.clock.sleep(ms, signal === undefined ? undefined : { signal }),
    random: (n) => crypto.getRandomValues(new Uint8Array(n)),
    sha256: async (data) => new Uint8Array(await crypto.subtle.digest('SHA-256', new Uint8Array(data))),
    stat: async (p) => {
      const s = await $.fs.stat(p, { resolve: true })
      return { kind: s.kind, isLink: s.isLink, realPath: s.realPath }
    },
  }
}

const isSet = (v: string | undefined): v is string => v !== undefined && v.trim() !== ''

/**
 * What can be told of the machine. The OS from `$.session.machine().sysname` (no program needed; `Windows_NT` on Windows), then
 * `uname -s` (`$.process.run` is CLI only), then `APPDATA` as the sign of Windows; the home folder from HOME (USERPROFILE first on
 * Windows). Either may stay unknown.
 */
async function knownOf($: EngineInterface): Promise<GuardKnown> {
  const env = { APPDATA: await $.env.get('APPDATA'), XDG_DATA_HOME: await $.env.get('XDG_DATA_HOME') }
  let sysname: string | undefined
  try {
    sysname = (await $.session.machine()).sysname
  } catch {
    sysname = undefined
  }
  if (!isSet(sysname)) {
    try {
      const r = await $.process.run(['uname', '-s'], { timeoutMs: 5_000 })
      if (r.exitCode === 0) sysname = r.stdout
    } catch {
      sysname = undefined
    }
  }
  const os = isSet(sysname) ? osFamily(sysname) : isSet(env.APPDATA) ? osFamily('win32') : undefined
  const homeVar = await $.env.get('HOME')
  const profile = await $.env.get('USERPROFILE')
  const home = os === 'windows' ? (isSet(profile) ? profile : homeVar) : isSet(homeVar) ? homeVar : os === undefined ? profile : undefined
  return { os, home: isSet(home) ? home : undefined, env }
}

/** The OS, the home folder and the two Monet folders (kept for the session once known); UnknownMachine when either cannot be told. */
async function machineOf($: EngineInterface): Promise<Machine> {
  if (machine !== undefined) return machine
  const k = await knownOf($)
  if (k.os === undefined) throw new UnknownMachine('Monet: cannot tell which system this is (no system name, no uname), so it cannot find the IDE.')
  if (k.home === undefined) throw new UnknownMachine('Monet: cannot tell the home folder (HOME is not set), so it cannot find the IDE.')
  machine = { os: k.os, home: k.home, privateRoot: privateRoot(k.os, k.env, k.home), workRoot: workRoot(k.os, k.home) }
  return machine
}

const minimum = MIN_CLAUDE_VERSION.join('.')

function tooOldText(): string {
  const v = claudeVersion === '' ? 'a version that could not be read' : claudeVersion
  return `Monet needs Claude Code ${minimum} or newer; this is ${v}. Update Claude Code, then start a new session.`
}

/** The versions this half carries: the protocol of tools.json and the plugin's version (spec §7.4). */
async function oursOf($: EngineInterface): Promise<Ours> {
  if (ours !== undefined) return ours
  const tools = JSON.parse(await $.fs.read(`${$.plugin.root}/tools.json`)) as { protocol?: unknown }
  const manifest = JSON.parse(await $.fs.read(`${$.plugin.root}/.claude-plugin/plugin.json`)) as { version?: unknown }
  if (typeof tools.protocol !== 'number' || typeof manifest.version !== 'string') throw new Error('Monet: tools.json or plugin.json is unreadable')
  ours = { protocol: tools.protocol, pluginVersion: manifest.version }
  return ours
}

const keyOf = (r: RunInfo): string => `${r.ide.pid}:${r.ide.startedAt}`

/** The IDEs for this session, best first, with the one picked through `/monet` first. */
async function candidatesOf($: EngineInterface, io: Io, m: Machine): Promise<{ list: RunInfo[]; reason: string }> {
  const runs = await readRunFiles(io, m.privateRoot)
  const pick = await pickIde(io, runs, await $.session.cwd(), m.os)
  const picked = pick.candidates.find((r) => keyOf(r) === pickedKey)
  if (picked === undefined) return { list: pick.candidates, reason: pick.reason }
  return { list: [picked, ...pick.candidates.filter((r) => r !== picked)], reason: `${ideLabel(picked)} (pid ${picked.ide.pid}), picked with /monet` }
}

/**
 * The first IDE that answers `/v1/state` with fitting versions. An IDE that does not answer is passed over for the next one (a
 * different IDE, never the same request again); a refusal or a version mismatch ends the search with its text.
 */
async function linkFor($: EngineInterface, io: Io, m: Machine): Promise<{ link: Link } | Outcome> {
  const { list: found } = await candidatesOf($, io, m)
  if (found.length === 0) return { ok: false, text: linkOffText('no-ide') }
  // The IDE this session is linked to stays first while it answers; the others are tried only when it does not.
  const linked = found.find((r) => keyOf(r) === linkedKey)
  const list = linked === undefined ? found : [linked, ...found.filter((r) => r !== linked)]
  const session = await $.session.id()
  for (const run of list) {
    const link = new Link(io, run, session)
    if (linkedKey === keyOf(run)) return { link }
    let check
    try {
      check = await checkVersions(link, await oursOf($))
    } catch (e) {
      if (e instanceof LinkError && e.kind === 'not-reachable') continue
      if (e instanceof LinkError) return { ok: false, text: `Monet: ${e.message}` }
      throw e
    }
    if (!check.fits || check.waiting === true) return { ok: false, text: check.text }
    linkedKey = keyOf(run)
    if (!toldLinked) {
      toldLinked = true
      try {
        $.ui.toast(check.text)
      } catch {
        // Nothing can be drawn here; the tools answer all the same.
      }
    }
    return { link }
  }
  return { ok: false, text: `${NOT_REACHABLE}: no running IDE answered (${list.length} tried). Run /monet to see the link.` }
}

async function serve($: EngineInterface, name: string, input: Record<string, unknown>): Promise<Outcome> {
  if (!claudeVersionOk(claudeVersion)) return { ok: false, text: tooOldText() }
  let m: Machine
  try {
    m = await machineOf($)
  } catch (e) {
    if (e instanceof UnknownMachine) return { ok: false, text: e.message }
    throw e
  }
  const io = ioOf($)
  const linked = await linkFor($, io, m)
  if (!('link' in linked)) return linked
  try {
    const text = await callTool(linked.link, name, input, (await io.now()) + CALL_DEADLINE_MS, { root: m.workRoot, os: m.os })
    if (addDir === 'not-yet') addDir = interactive ? 'wanted' : (await workFolderAllowed($, m)) ? 'added' : 'not-added'
    return { ok: true, text }
  } catch (e) {
    if (!(e instanceof LinkError)) throw e
    if (e.kind === 'not-reachable') linkedKey = undefined
    return { ok: false, text: e.message.startsWith(NOT_REACHABLE) ? e.message : `Monet: ${e.message}` }
  }
}

/**
 * Whether Claude may already read in the work folder (it was added before, or a rule allows it): then neither the offer nor
 * the "type /add-dir" text is needed. A check that fails counts as no.
 */
async function workFolderAllowed($: EngineInterface, m: Machine): Promise<boolean> {
  try {
    const probe = `${m.workRoot}${m.os === 'windows' ? '\\' : '/'}customizations`
    return (await $.tool.check({ tool: 'Read', input: { file_path: probe } })).decision === 'allow'
  } catch {
    return false
  }
}

/** The answer with the "type /add-dir" text, once, where the offer could not be made or was declined. */
function withAddDirHint(text: string): string {
  if (addDir !== 'not-added' || addDirHintGiven) return text
  addDirHintGiven = true
  return `${text}\n\n${ADD_DIR_TEXT}`
}

/** `/monet [n]`: the link's state, the IDEs found (best first), and with `n` the IDE to use. */
async function monetCommand($: EngineInterface, args: string): Promise<string> {
  if (!claudeVersionOk(claudeVersion)) return tooOldText()
  let m: Machine
  try {
    m = await machineOf($)
  } catch (e) {
    if (e instanceof UnknownMachine) return e.message
    throw e
  }
  const io = ioOf($)
  const lines: string[] = []
  const n = args.trim() === '' ? undefined : Number(args.trim())
  const before = await candidatesOf($, io, m)
  if (before.list.length === 0) return linkOffText('no-ide')
  if (n !== undefined) {
    const chosen = Number.isInteger(n) ? before.list[n - 1] : undefined
    if (chosen === undefined) return `Monet: no IDE number ${args.trim()}; run /monet to see the list.`
    pickedKey = keyOf(chosen)
    linkedKey = undefined
  }
  const found = n === undefined ? before : await candidatesOf($, io, m)
  lines.push(`Monet · ${found.reason}`)
  found.list.forEach((r, i) => lines.push(`  ${i + 1}. ${ideLabel(r)} (pid ${r.ide.pid})${r.projects.length > 0 ? ` · ${r.projects.join(', ')}` : ''}`))
  if (found.list.length > 1) lines.push('Type /monet <number> to use another IDE.')
  const linked = await linkFor($, io, m)
  lines.push('link' in linked ? `Monet: linked to ${ideLabel(linked.link.run)}.` : linked.text)
  if (addDir === 'added') lines.push(`The work folder ${m.workRoot} is part of this session.`)
  else if (addDir === 'not-added') lines.push(ADD_DIR_TEXT)
  return lines.join('\n')
}

export const register: Register = (on) => {
  on('session.start', async ($, e, next) => {
    const started = await next(e)
    resetSession(e.isInteractive)
    try {
      claudeVersion = (await $.session.version()).version
    } catch {
      claudeVersion = ''
    }
    if (!claudeVersionOk(claudeVersion)) {
      try {
        $.ui.toast(tooOldText())
      } catch {
        // Nothing can be drawn here; the tools and /monet say it too.
      }
    }
    // Below 2.1.326 there is no tool.run, so nothing could answer the tools: none are registered, and /monet says the minimum.
    if (claudeVersionAtLeast(claudeVersion, TOOL_RUN_SINCE)) {
      try {
        const defs = JSON.parse(await $.fs.read(`${$.plugin.root}/tools.json`)) as { tools?: unknown }
        for (const t of Array.isArray(defs.tools) ? defs.tools : []) {
          const tool = t as { name?: unknown; description?: unknown; inputSchema?: unknown }
          if (typeof tool.name !== 'string' || typeof tool.description !== 'string') continue
          const inputSchema = tool.inputSchema !== null && typeof tool.inputSchema === 'object' ? (tool.inputSchema as Record<string, unknown>) : undefined
          try {
            // The full name it answers (`mcp__monet__<name>`) is what tool.run is matched against below.
            const { tool: full } = await $.tool.register({ name: tool.name, description: tool.description, inputSchema, isDeferred: false })
            ourTools.set(full, tool.name)
          } catch {
            // One tool that cannot be registered does not keep the others out.
          }
        }
      } catch {
        // tools.json unreadable: no tools; /monet still answers.
      }
    }
    try {
      await $.command.register({ name: 'monet', description: 'Monet: the link to the IDE, and which IDE to use', argumentHint: '[IDE number]' })
    } catch {
      // The command is a convenience; the tools work without it.
    }
    return started
  })

  // Claude's file tools never reach the private folder (run files with the token). Registered before the tools are served.
  // Grep and Glob stay in the list although this machine's generated tool types (claude-code-tools) lack them (findings
  // §18.12): other builds have them. Only those two names are cast, so the other four are still checked against the types.
  on('tool.call', { tool: ['Read', 'Write', 'Edit', 'NotebookEdit', 'Grep' as never, 'Glob' as never] }, async ($, e, next) => {
    const call = e as unknown as Record<string, unknown>
    const paths = guardedPaths(call)
    if (paths.length > 0) {
      const io = ioOf($)
      const cwd = await $.session.cwd()
      let m: Machine | undefined
      try {
        m = await machineOf($)
      } catch (err) {
        if (!(err instanceof UnknownMachine)) throw err
      }
      if (m !== undefined) {
        for (const raw of paths) {
          const p = guardTarget(raw, m.home, cwd, m.os)
          if (await isInPrivateFolder(io, m.privateRoot, p, m.os)) {
            const where = await judgedLocation(io, p, m.os)
            return {
              deny: where === null
                ? `Monet: ${String(call.tool)} refused: where ${raw} leads cannot be told, so it counts as outside what Monet allows.`
                : `Monet: ${String(call.tool)} refused: ${raw} is in Monet's private folder (${m.privateRoot}), which holds the link's token.`,
            }
          }
        }
      } else {
        const k = await knownOf($)
        // The system or home folder cannot be told: refuse only where the private folder can be, let every other path through.
        const roots = candidatePrivateRoots(k)
        for (const raw of paths) {
          const os = k.os ?? osForUnknown(raw)
          const p = guardTarget(raw, k.home ?? '', cwd, os)
          if (await inAnyPrivateRoot(io, roots, p, [raw], os)) {
            return { deny: `Monet: ${String(call.tool)} refused: ${raw} may be in Monet's private folder, which holds the link's token (the system or home folder could not be told, so every place it can be is refused).` }
          }
        }
      }
    }
    return next(e)
  }).catch(($, e, next) => (next.called ? next(e) : { deny: 'Monet: the private-folder guard failed, so this call is refused.' }))

  // Our tools are answered only here, after Claude Code's permission check (spec §7.3).
  on('tool.run', { tool: /^mcp__monet__/ }, async ($, e, next) => {
    const name = ourTools.get(String(e.tool))
    if (name === undefined) return next(e)
    const input: Record<string, unknown> = {}
    for (const [k, v] of Object.entries(e)) if (!RESERVED.has(k)) input[k] = v
    const outcome = await serve($, name, input)
    const text = withAddDirHint(outcome.text)
    return outcome.ok ? { result: text } : { deny: text }
  }).catch(() => ({ deny: 'Monet connector error' }))

  // The work-folder offer: `/add-dir` rejects inside tool.run, so it starts here, after the turn, not awaited (findings §18.16).
  on('turn.complete', async ($, e, next) => {
    const done = await next(e)
    if (addDir === 'wanted' && e.agentId === undefined) {
      addDir = 'asked'
      try {
        const m = await machineOf($)
        if (await workFolderAllowed($, m)) {
          addDir = 'added'
        } else {
          // Resolves `{}` whether the person adds the folder or not: classic.DirectoryAdded says which.
          void $.command.run({ command: 'add-dir', args: m.workRoot }).then(
            () => {
              if (addDir === 'asked') addDir = 'not-added'
            },
            () => {
              if (addDir === 'asked') addDir = 'not-added'
            },
          )
        }
      } catch {
        addDir = 'not-added'
      }
    }
    return done
  })

  on('classic.DirectoryAdded', async ($, e, next) => {
    try {
      const m = await machineOf($)
      if (isInside(e.directory, m.workRoot, m.os)) addDir = 'added'
    } catch {
      // Unknown folders: the offer's state stays as it is.
    }
    return next(e)
  }).catch(($, e, next) => next(e)) // It only watches: a failure here never stands in the way of the folder being added.

  on('command.run', { command: 'monet' }, async ($, e) => ({ text: await monetCommand($, e.args) })).catch(() => ({
    text: 'Monet: /monet failed. Try again; if it keeps failing, restart the session.',
  }))
}
