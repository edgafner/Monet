// Folders and real locations (spec §5, §7.2, §7.3). One OS vocabulary for every source of an OS name.
import type { Io } from './io.ts'

export type OsFamily = 'mac' | 'linux' | 'windows'

/**
 * The family of an OS name as `uname -s` (`Darwin`, `Linux`), node (`darwin`, `linux`, `win32`) or Java's `os.name` (`Mac OS X`,
 * `Linux`, `Windows 11`) spells it, case-insensitively: `darwin…`/`mac…` → mac, `win…` → windows, anything else → linux. On
 * Windows a `uname` from Git Bash, MSYS2 or Cygwin says `MINGW64_NT-10.0…`, `MSYS_NT-…` or `CYGWIN_NT-…`: windows too.
 */
export function osFamily(name: string): OsFamily {
  const n = name.trim().toLowerCase()
  if (n.startsWith('darwin') || n.startsWith('mac')) return 'mac'
  if (n.startsWith('win') || n.startsWith('mingw') || n.startsWith('msys') || n.startsWith('cygwin')) return 'windows'
  return 'linux'
}

function sepOf(os: OsFamily): string {
  return os === 'windows' ? '\\' : '/'
}

function isSep(c: string | undefined, os: OsFamily): boolean {
  return c === '/' || (os === 'windows' && c === '\\')
}

/** `base` and `parts` joined with the OS's separator; `base`'s trailing separators are dropped (a root keeps its one). */
function joinPath(os: OsFamily, base: string, ...parts: string[]): string {
  let b = base
  while (b.length > 1 && isSep(b[b.length - 1], os)) b = b.slice(0, -1)
  if (parts.length === 0) return b
  return (b.length > 0 && isSep(b[b.length - 1], os) ? b : b + sepOf(os)) + parts.join(sepOf(os))
}

/** The private folder (run files, seen IDEs), as the IDE's `MonetPaths.privateRootFor`: a blank variable counts as unset. */
export function privateRoot(os: OsFamily, env: Record<string, string | undefined>, home: string): string {
  const set = (v: string | undefined): v is string => v !== undefined && v.trim() !== ''
  if (os === 'mac') return joinPath(os, home, 'Library', 'Application Support', 'Monet')
  if (os === 'windows') return joinPath(os, set(env.APPDATA) ? env.APPDATA : joinPath(os, home, 'AppData', 'Roaming'), 'Monet')
  return joinPath(os, set(env.XDG_DATA_HOME) ? env.XDG_DATA_HOME : joinPath(os, home, '.local', 'share'), 'monet')
}

/** The work folder, `<home>/.monet`. */
export function workRoot(os: OsFamily, home: string): string {
  return joinPath(os, home, '.monet')
}

/**
 * Where `p` really is: `$.fs.stat(p, { resolve: true }).realPath` (absolute, links followed, `.` and `..` folded; findings
 * §18.7). Null when the path is missing, leads nowhere, or is empty (an empty path is never the current folder).
 */
export async function realPath(io: Io, p: string): Promise<string | null> {
  if (p === '') return null
  try {
    return (await io.stat(p, { resolve: true })).realPath ?? null
  } catch {
    return null
  }
}

function isMissing(e: unknown): boolean {
  const code = (e as { code?: unknown } | null)?.code
  const text = e instanceof Error ? e.message : String(e)
  return code === 'ENOENT' || /\bENOENT\b/.test(text)
}

/** `p` split into its parent and last name, trailing separators dropped; null at a root or for a single relative name. */
function splitLast(p: string, os: OsFamily): { parent: string; name: string } | null {
  let end = p.length
  while (end > 1 && isSep(p[end - 1], os)) end--
  const s = p.slice(0, end)
  let i = s.length - 1
  while (i >= 0 && !isSep(s[i], os)) i--
  if (i < 0) return null
  const name = s.slice(i + 1)
  if (name === '') return null
  let parentEnd = i
  while (parentEnd > 0 && isSep(s[parentEnd - 1], os)) parentEnd--
  const parent = parentEnd === 0 ? s.slice(0, 1) : s.slice(0, parentEnd)
  // `C:` alone is the drive's current folder, not its root.
  return { parent: os === 'windows' && /^[A-Za-z]:$/.test(parent) ? `${parent}\\` : parent, name }
}

/**
 * The real location `p` is judged by: its own `realPath` when it exists; for a path not there yet (`stat` rejects ENOENT),
 * the `realPath` of its nearest existing ancestor with the missing names appended. Null when that cannot be told: an empty
 * path, a link that leads nowhere, any other `stat` failure, or a `.`/`..` among the missing names (the system would fold
 * those against folders that are not there).
 */
export async function judgedLocation(io: Io, p: string, os: OsFamily): Promise<string | null> {
  if (p === '') return null
  const missing: string[] = []
  let current = p
  for (;;) {
    let stat
    try {
      stat = await io.stat(current, { resolve: true })
    } catch (e) {
      if (!isMissing(e)) return null
      const cut = splitLast(current, os)
      if (cut === null) return null
      missing.unshift(cut.name)
      current = cut.parent
      continue
    }
    if (stat.realPath === undefined || stat.realPath === '') return null
    if (missing.some((n) => n === '.' || n === '..')) return null
    return missing.length === 0 ? stat.realPath : joinPath(os, stat.realPath, ...missing)
  }
}

/** Whether `target` is `root` or inside it; case-insensitive on mac and windows (a case alias keeps its spelling in `realPath`). */
export function isInside(root: string, target: string, os: OsFamily): boolean {
  const norm = (s: string): string => {
    let t = os === 'windows' ? s.replace(/\\/g, '/') : s
    if (os !== 'linux') t = t.normalize('NFC').toLowerCase()
    while (t.length > 1 && t.endsWith('/')) t = t.slice(0, -1)
    return t
  }
  const r = norm(root)
  const t = norm(target)
  return t === r || t.startsWith(r === '/' ? '/' : `${r}/`)
}

/**
 * Whether Claude's file tools must be refused `p` (spec §7.3): its real location is in the private folder, judged against the
 * folder's real location and its spelling as given. A path whose location cannot be told counts as inside (the guard fails
 * closed): for example a link that leads nowhere, which a Write would follow to create its target.
 */
export async function isInPrivateFolder(io: Io, privateRootPath: string, p: string, os: OsFamily): Promise<boolean> {
  const target = await judgedLocation(io, p, os)
  if (target === null) return true
  const root = (await judgedLocation(io, privateRootPath, os)) ?? privateRootPath
  return isInside(root, target, os) || isInside(privateRootPath, target, os)
}

/**
 * Whether a file path in an IDE answer may be used (spec §7.2): its real location is in the work folder. An empty path, or one
 * whose location cannot be told, is refused. (A null `sourcePath` means "no path" and is never passed here.)
 */
export async function answerPathAllowed(io: Io, workRootPath: string, p: string, os: OsFamily): Promise<boolean> {
  const target = await judgedLocation(io, p, os)
  if (target === null) return false
  const root = (await judgedLocation(io, workRootPath, os)) ?? workRootPath
  return isInside(root, target, os)
}
