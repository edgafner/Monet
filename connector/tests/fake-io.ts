// A test Io: the file calls go to the real file system (tests use temp folders only), the network goes to a handler that
// stands for the IDE, and the clock is fake (`sleep` moves it on). The fake IDE signs with node:crypto, an implementation
// independent of hooks/lib/sign.ts.
import { createHash, createHmac, randomBytes } from 'node:crypto'
import { promises as fs, readFileSync } from 'node:fs'
import type { Io, IoEntry, IoStat, IoReply, IoRequest } from '../../claude-plugin/hooks/lib/io.ts'
import type { RunInfo } from '../../claude-plugin/hooks/lib/runfiles.ts'

export const CONTRACT_DIR = new URL('../contract/', import.meta.url)
export const TOOLS_JSON = new URL('../../claude-plugin/tools.json', import.meta.url)

export function readJson(url: URL): any {
  return JSON.parse(readFileSync(url, 'utf8'))
}

export type FakeRequest = IoRequest & { url: string }
export type FakeHandler = (req: FakeRequest, io: FakeIo) => IoReply | 'hang' | Promise<IoReply | 'hang'>

export class FakeIo implements Io {
  time: number
  fetchCalls: number
  requests: FakeRequest[]
  handler: FakeHandler

  constructor(handler: FakeHandler, time: number = 1_790_000_000_000) {
    this.handler = handler
    this.time = time
    this.fetchCalls = 0
    this.requests = []
  }

  readText(p: string): Promise<string> {
    return fs.readFile(p, 'utf8')
  }

  async list(dir: string): Promise<IoEntry[]> {
    const entries = await fs.readdir(dir, { withFileTypes: true })
    // As the mods API: a symbolic link is `other` with isLink, never followed.
    return entries.map((e) => ({ name: e.name, kind: e.isDirectory() ? 'dir' : e.isFile() ? 'file' : 'other', isLink: e.isSymbolicLink() }))
  }

  async exists(p: string): Promise<boolean> {
    try {
      await fs.lstat(p)
      return true
    } catch {
      return false
    }
  }

  async fetch(url: string, init: IoRequest): Promise<IoReply> {
    this.fetchCalls++
    const req = { url, method: init.method, headers: { ...init.headers }, body: init.body }
    this.requests.push(req)
    const reply = await this.handler(req, this)
    if (reply === 'hang') return new Promise<IoReply>(() => {})
    return reply
  }

  async now(): Promise<number> {
    return this.time
  }

  // Ends after the other pending work of this turn (a fetch answered by the handler wins a race against it); an aborted
  // sleep rejects and leaves the clock alone, as `$.clock.sleep(ms, { signal })` does.
  async sleep(ms: number, signal?: AbortSignal): Promise<void> {
    await new Promise<void>((resolve) => setImmediate(resolve))
    if (signal?.aborted) throw new Error('sleep aborted')
    this.time += ms
  }

  random(n: number): Uint8Array {
    return new Uint8Array(randomBytes(n))
  }

  async sha256(data: Uint8Array): Promise<Uint8Array> {
    return new Uint8Array(createHash('sha256').update(data).digest())
  }

  // As `$.fs.stat(p, { resolve: true })`: rejects ENOENT for a missing path; a link that leads nowhere is `other` without realPath.
  async stat(p: string, _opts: { resolve: true }): Promise<IoStat> {
    const own = await fs.lstat(p)
    try {
      const target = await fs.stat(p)
      return { kind: target.isFile() ? 'file' : target.isDirectory() ? 'dir' : 'other', isLink: own.isSymbolicLink(), realPath: await fs.realpath(p) }
    } catch {
      return { kind: 'other', isLink: own.isSymbolicLink() }
    }
  }
}

export function fakeIo(handler: FakeHandler, time?: number): FakeIo {
  return new FakeIo(handler, time)
}

// ---- the fake IDE ----

const SIGNING = readJson(new URL('signing.json', CONTRACT_DIR))
export const TOKEN_HEX: string = SIGNING.token
export const OTHER_TOKEN_HEX = 'ff'.repeat(32)

function hex(b: Buffer): string {
  return b.toString('hex')
}

export function nodeRequestMac(tokenHex: string, method: string, path: string, nonce: string, time: string, body: string): string {
  const bodyHash = hex(createHash('sha256').update(body, 'utf8').digest())
  return hex(createHmac('sha256', Buffer.from(tokenHex, 'hex')).update(`monet-req-v1\n${method}\n${path}\n${nonce}\n${time}\n${bodyHash}`, 'utf8').digest())
}

export function nodeResponseMac(tokenHex: string, nonce: string, status: number, body: string): string {
  const bodyHash = hex(createHash('sha256').update(body, 'utf8').digest())
  return hex(createHmac('sha256', Buffer.from(tokenHex, 'hex')).update(`monet-resp-v1\n${nonce}\n${status}\n${bodyHash}`, 'utf8').digest())
}

export const PORT = 50123

/** The work folder the tool calls of the specs check answer paths against (not on disk: judged by its spelling). */
export const WORK_FOLDER: { root: string; os: 'linux' } = { root: '/fake-home/.monet', os: 'linux' }

export function runInfo(overrides: Partial<RunInfo> = {}): RunInfo {
  return {
    protocol: 1,
    host: '127.0.0.1',
    port: PORT,
    token: TOKEN_HEX,
    ide: { name: 'IntelliJ IDEA', version: '2026.3.1', build: 'IU-263.8311.100', pid: 4242, startedAt: 1_789_999_000_000, configDir: '/cfg', pluginsDir: '/plugins' },
    pluginVersion: '1.0.0',
    projects: [],
    ...overrides,
  }
}

/** What the fake IDE saw of a request that passed its checks. */
export type Seen = { method: string; path: string; body: unknown; nonce: string; session: string }

/**
 * A fake IDE in front of `answer`: it checks each request as the real one does (127.0.0.1:<PORT>, the four headers, time
 * digits within 60 s, a fresh nonce, the request MAC) and answers a refused request unsigned (401), as the real one does. An
 * accepted request gets `answer`'s status and body, signed with `tokenHex` for the request's nonce.
 */
export function fakeIde(
  answer: (seen: Seen, io: FakeIo) => { status: number; body: unknown } | 'hang',
  tokenHex: string = TOKEN_HEX,
): FakeHandler & { seen: Seen[]; refused: string[] } {
  const seen: Seen[] = []
  const refused: string[] = []
  const nonces = new Set<string>()
  const handler = (req: FakeRequest, io: FakeIo): IoReply | 'hang' => {
    const refuse = (why: string): IoReply => {
      refused.push(why)
      return { status: 401, headers: { 'Content-Type': 'application/json' }, text: JSON.stringify({ error: why }) }
    }
    const url = new URL(req.url)
    if (url.protocol !== 'http:' || url.host !== `127.0.0.1:${PORT}` || url.search !== '') return refuse('host refused')
    const path = url.pathname
    if (!/^\/[A-Za-z0-9._~/-]*$/.test(path)) return refuse('bad path')
    const h: Record<string, string> = {}
    for (const [k, v] of Object.entries(req.headers)) h[k.toLowerCase()] = v
    const nonce = h['x-monet-nonce'], time = h['x-monet-time'], session = h['x-monet-session'], sig = h['x-monet-signature']
    if (!nonce || !time || !session || !sig) return refuse('signature headers missing')
    if (!/^[0-9]{1,19}$/.test(time) || Math.abs(Number(time) - io.time) > 60_000) return refuse('time')
    if (sig !== nodeRequestMac(TOKEN_HEX, req.method, path, nonce, time, req.body)) return refuse('signature invalid')
    if (nonces.has(nonce)) return refuse('nonce reused')
    nonces.add(nonce)
    const s: Seen = { method: req.method, path, body: req.body === '' ? {} : JSON.parse(req.body), nonce, session }
    seen.push(s)
    const a = answer(s, io)
    if (a === 'hang') return 'hang'
    const text = JSON.stringify(a.body)
    return {
      status: a.status,
      // Mixed case on purpose: the link must match header names case-insensitively.
      headers: { 'Content-Type': 'application/json; charset=utf-8', 'X-Monet-Nonce': nonce, 'X-Monet-Signature': nodeResponseMac(tokenHex, nonce, a.status, text) },
      text,
    }
  }
  return Object.assign(handler, { seen, refused })
}
