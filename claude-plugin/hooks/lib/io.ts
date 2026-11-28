// Everything the connector logic needs from Claude Code, injected. register.tsx builds it from literal `$.fs.*`,
// `$.http.fetch`, `$.clock.now/sleep`, `crypto.subtle.digest('SHA-256', …)` and `crypto.getRandomValues` calls; the tests
// build it over node:fs and a fake IDE. There is no HMAC here: in mods `crypto.subtle` has only `digest` (findings §18.17),
// so sign.ts builds HMAC-SHA256 on `sha256`.

export type IoEntry = { name: string; kind: string; isLink: boolean }

export type IoRequest = { method: string; headers: Record<string, string>; body: string }

/** `$.http.fetch`'s answer: header names come lower-cased there (findings §18.6); link.ts lower-cases them again anyway. */
export type IoReply = { status: number; headers: Record<string, string>; text: string }

/** `$.fs.stat(p, { resolve: true })`: `realPath` is absolute with every link followed and `.`/`..` folded, absent when the path leads nowhere. */
export type IoStat = { kind: string; isLink: boolean; realPath?: string }

export type Io = {
  readText(p: string): Promise<string>
  list(dir: string): Promise<IoEntry[]>
  exists(p: string): Promise<boolean>
  fetch(url: string, init: IoRequest): Promise<IoReply>
  /** Epoch milliseconds. */
  now(): Promise<number>
  /** `$.clock.sleep(ms, { signal })`: rejects at once when `signal` aborts. */
  sleep(ms: number, signal?: AbortSignal): Promise<void>
  random(n: number): Uint8Array
  sha256(data: Uint8Array): Promise<Uint8Array>
  /** Rejects (`… failed: ENOENT`) for a missing path. */
  stat(p: string, opts: { resolve: true }): Promise<IoStat>
}
