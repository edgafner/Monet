import type { OsFamily } from './paths.ts'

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
