// The IDEs' run files (`<private>/run/ide-<pid>.json`, written by the IDE's RunFile.kt) and the choice of IDE (spec §7.2, §7.3).
// Never logs a file's content: it holds the token.
import type { Io } from './io.ts'
import { isInside, realPath, type OsFamily } from './paths.ts'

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

/** The IDE's shown name, for example "IntelliJ IDEA 2026.3.1". */
export function ideLabel(run: RunInfo): string {
  return `${run.ide.name} ${run.ide.version}`
}

/** The IDEs for a session in order, best first; `chosen` is the first (the convenience for "use one"). */
export type IdePick = { candidates: RunInfo[]; chosen?: RunInfo; reason: string }

/**
 * The IDEs for a session in `sessionDir` (spec §7.3), best first: those with that folder (or a folder above it) open, started
 * last first, then all others, started last first. Folders are compared by real location (links resolved, the spelling as
 * given when a folder is gone), case-insensitively on mac and windows. The mod tries the next candidate when one does not
 * answer `/v1/state`: another IDE, never the same request again. `reason` says which was chosen and why.
 */
export async function pickIde(io: Io, runs: RunInfo[], sessionDir: string, os: OsFamily): Promise<IdePick> {
  if (runs.length === 0) return { candidates: [], reason: 'no IDE with the Monet plugin is running' }
  const real = async (p: string): Promise<string> => (await realPath(io, p)) ?? p
  const session = await real(sessionDir)
  const newestFirst = (xs: RunInfo[]): RunInfo[] => [...xs].sort((a, b) => b.ide.startedAt - a.ide.startedAt)
  const open: RunInfo[] = []
  const others: RunInfo[] = []
  for (const r of runs) {
    let has = false
    for (const p of r.projects) if (p !== '' && isInside(await real(p), session, os)) has = true
    ;(has ? open : others).push(r)
  }
  const candidates = [...newestFirst(open), ...newestFirst(others)]
  const chosen = candidates[0]
  if (chosen === undefined) return { candidates, reason: 'no IDE with the Monet plugin is running' }
  const reason = open.length === 1
    ? `${ideLabel(chosen)} has this folder open`
    : open.length > 1
      ? `${open.length} IDEs have this folder open; using ${ideLabel(chosen)} (pid ${chosen.ide.pid}), started last`
      : `no IDE has this folder open; using ${ideLabel(chosen)} (pid ${chosen.ide.pid}), started last`
  return { candidates, chosen, reason }
}
