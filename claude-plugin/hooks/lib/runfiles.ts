// The IDEs' run files (`<private>/run/ide-<pid>.json`, written by the IDE's RunFile.kt) and the choice of IDE (spec §7.2, §7.3).
// Never logs a file's content: it holds the token.
import type { Io } from './io.ts'

export type IdeInfo = { name: string; version: string; build: string; pid: number; startedAt: number; configDir: string; pluginsDir: string }

/** One running IDE: the loopback address and port, the token (32 bytes as lowercase hex), our plugin's version, the open projects. */
export type RunInfo = { protocol: number; host: string; port: number; token: string; ide: IdeInfo; pluginVersion: string; projects: string[] }

const RUN_FILE = /^ide-[0-9]{1,19}\.json$/

/** Only an IPv4 loopback address (127.0.0.0/8, digits only) is ever contacted; the IDE writes 127.0.0.1. */
export function isLoopbackHost(host: string): boolean {
  const m = /^127\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$/.exec(host)
  return m !== null && m.slice(1).every((o) => Number(o) <= 255)
}

const isString = (v: unknown): v is string => typeof v === 'string'
const isWhole = (v: unknown): v is number => typeof v === 'number' && Number.isSafeInteger(v)

/** The run file's content when it has every field of the right type, a loopback host, a port and a 32-byte hex token; else null. */
export function parseRunInfo(text: string): RunInfo | null {
  let v: unknown
  try {
    v = JSON.parse(text)
  } catch {
    return null
  }
  if (v === null || typeof v !== 'object') return null
  const r = v as Record<string, unknown>
  const ide = r.ide as Record<string, unknown> | null | undefined
  if (!isWhole(r.protocol) || !isString(r.host) || !isWhole(r.port) || !isString(r.token) || !isString(r.pluginVersion)) return null
  if (!Array.isArray(r.projects) || !r.projects.every(isString)) return null
  if (ide === null || typeof ide !== 'object') return null
  if (!isString(ide.name) || !isString(ide.version) || !isString(ide.build) || !isWhole(ide.pid) || !isWhole(ide.startedAt)) return null
  if (!isString(ide.configDir) || !isString(ide.pluginsDir)) return null
  if (!isLoopbackHost(r.host) || r.port < 1 || r.port > 65535 || !/^[0-9a-f]{64}$/.test(r.token)) return null
  return {
    protocol: r.protocol,
    host: r.host,
    port: r.port,
    token: r.token,
    ide: { name: ide.name, version: ide.version, build: ide.build, pid: ide.pid, startedAt: ide.startedAt, configDir: ide.configDir, pluginsDir: ide.pluginsDir },
    pluginVersion: r.pluginVersion,
    projects: [...r.projects],
  }
}

/**
 * Every readable run file in `<privateRoot>/run`: plain files named `ide-<digits>.json` only (a link, a folder or another name is
 * skipped, never followed), with a loopback host. A missing folder means no IDE.
 */
export async function readRunFiles(io: Io, privateRoot: string): Promise<RunInfo[]> {
  const dir = `${privateRoot.replace(/[\\/]+$/, '')}/run`
  let entries
  try {
    entries = await io.list(dir)
  } catch {
    return []
  }
  const runs: RunInfo[] = []
  for (const e of entries.filter((x) => RUN_FILE.test(x.name) && x.kind === 'file' && !x.isLink).sort((a, b) => a.name.localeCompare(b.name))) {
    let text
    try {
      text = await io.readText(`${dir}/${e.name}`)
    } catch {
      continue
    }
    const run = parseRunInfo(text)
    if (run !== null) runs.push(run)
  }
  return runs
}

function trimmed(p: string): string {
  let t = p
  while (t.length > 1 && (t.endsWith('/') || t.endsWith('\\'))) t = t.slice(0, -1)
  return t
}

function opens(project: string, folder: string): boolean {
  const p = trimmed(project)
  const f = trimmed(folder)
  return f === p || f.startsWith(`${p}/`) || f.startsWith(`${p}\\`)
}

/** The IDE's shown name, for example "IntelliJ IDEA 2026.3.1". */
export function ideLabel(run: RunInfo): string {
  return `${run.ide.name} ${run.ide.version}`
}

/**
 * The IDE for a session in `sessionDir` (spec §7.3): one that has that folder (or a folder above it) open; of several, the one
 * started last. When none has it open, the one started last of all. `reason` says which and why.
 */
export function pickIde(runs: RunInfo[], sessionDir: string): { chosen?: RunInfo; reason: string } {
  if (runs.length === 0) return { reason: 'no IDE with the Monet plugin is running' }
  const newest = (xs: RunInfo[]): RunInfo => xs.reduce((a, b) => (b.ide.startedAt > a.ide.startedAt ? b : a))
  const open = runs.filter((r) => r.projects.some((p) => opens(p, sessionDir)))
  if (open.length === 1) return { chosen: open[0], reason: `${ideLabel(open[0])} has this folder open` }
  if (open.length > 1) {
    const chosen = newest(open)
    return { chosen, reason: `${open.length} IDEs have this folder open; using ${ideLabel(chosen)} (pid ${chosen.ide.pid}), started last` }
  }
  const chosen = newest(runs)
  return { chosen, reason: `no IDE has this folder open; using ${ideLabel(chosen)} (pid ${chosen.ide.pid}), started last` }
}
