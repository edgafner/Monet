import type { Io } from './io.ts'
import { isInside, judgedLocation, privateRoot, type OsFamily } from './paths.ts'

// The path fields of Claude's file tools that the private-folder guard checks (spec §7.3, findings §18.12): Read, Write and
// Edit `file_path`, NotebookEdit `notebook_path`, Grep and Glob `path`.
export const GUARDED_FIELDS: readonly string[] = ['file_path', 'path', 'notebook_path']

/** Every string among the guarded fields of a tool's input; any other value is left out. */
export function guardedPaths(input: Record<string, unknown>): string[] {
  const out: string[] = []
  for (const field of GUARDED_FIELDS) {
    const v = input[field]
    if (typeof v === 'string') out.push(v)
  }
  return out
}

/**
 * The path the guard judges for a tool's raw path value: `~` and `~/…` (also `~\…` on windows) under `home`, a relative path
 * under the session folder `cwd`, an absolute one as given (`/…`; on windows also `C:\…`, `C:/…` and `\\server\…`).
 */
export function guardTarget(raw: string, home: string, cwd: string, os: OsFamily): string {
  const sep = os === 'windows' ? '\\' : '/'
  const isSep = (c: string | undefined): boolean => c === '/' || (os === 'windows' && c === '\\')
  const join = (base: string, rest: string): string => (isSep(base[base.length - 1]) ? base + rest : base + sep + rest)
  if (raw === '~') return home
  if (raw.startsWith('~') && isSep(raw[1])) return join(home, raw.slice(2))
  if (raw.startsWith('/') || (os === 'windows' && (/^[A-Za-z]:[\\/]/.test(raw) || raw.startsWith('\\')))) return raw
  return raw === '' ? raw : join(cwd, raw)
}

/** What the guard knows of the machine: the OS and home folder may be unknown (a session where no program runs, no HOME). */
export type GuardKnown = { os?: OsFamily; home?: string; env: Record<string, string | undefined> }

const isSet = (v: string | undefined): v is string => v !== undefined && v.trim() !== ''

/**
 * Every private folder `privateRoot` can give from what is known: the one folder when the OS and home folder are known; else
 * each OS's form that can be built (all three from a home folder; `%APPDATA%\Monet` and `$XDG_DATA_HOME/monet` without one).
 */
export function candidatePrivateRoots(k: GuardKnown): string[] {
  const out = new Set<string>()
  for (const os of k.os === undefined ? (['mac', 'linux', 'windows'] as const) : [k.os]) {
    if (isSet(k.home)) out.add(privateRoot(os, k.env, k.home))
    else if (os === 'windows' && isSet(k.env.APPDATA)) out.add(privateRoot(os, k.env, ''))
    else if (os === 'linux' && isSet(k.env.XDG_DATA_HOME)) out.add(privateRoot(os, k.env, ''))
  }
  return [...out]
}

/** The private folder's place under a home folder, in each OS's form: what a path in it looks like when the home is unknown. */
export const PRIVATE_ROOT_SHAPES: readonly RegExp[] = [
  /(^|[\\/])Library[\\/]Application Support[\\/]Monet([\\/]|$)/i,
  /(^|[\\/])\.local[\\/]share[\\/]monet([\\/]|$)/i,
  /(^|[\\/])AppData[\\/]Roaming[\\/]Monet([\\/]|$)/i,
]

/** The OS to read a path by when the system is unknown: windows for a drive letter or a backslash, else case-insensitive `/` paths. */
export function osForUnknown(p: string): OsFamily {
  return /^[A-Za-z]:|\\/.test(p) ? 'windows' : 'mac'
}

/**
 * The guard's fallback where the OS or home folder cannot be told: whether `p` (its real location, or as spelled, or any of
 * `alsoSpelled`) is inside one of `roots` (as given or at their real location) or has the shape of a private folder. Every
 * other path is let through: the fallback never refuses all file tools.
 */
export async function inAnyPrivateRoot(io: Io, roots: readonly string[], p: string, alsoSpelled: readonly string[], os: OsFamily): Promise<boolean> {
  const target = await judgedLocation(io, p, os)
  const spellings = [...(target === null ? [] : [target]), p, ...alsoSpelled]
  const rootForms: string[] = []
  for (const r of roots) {
    rootForms.push(r)
    const real = await judgedLocation(io, r, os)
    if (real !== null) rootForms.push(real)
  }
  return spellings.some((s) => PRIVATE_ROOT_SHAPES.some((re) => re.test(s)) || rootForms.some((r) => isInside(r, s, os)))
}
