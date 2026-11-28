// The connector's side of the link (spec §7.2): signed requests to a loopback address from a run file, signed answers only.
// Neither the token nor a signature is ever logged or put into an error.
import type { Io, IoReply } from './io.ts'
import { isLoopbackHost, ideLabel, type RunInfo } from './runfiles.ts'
import { bytesToHex, equalsConstantTime, hexToBytes, requestMac, responseMac } from './sign.ts'
import { linkOffText } from './texts.ts'
import { versionFits } from './version.ts'

/** The one text for every answer the connector cannot trust or did not get (ruling: never act on it, never retry). */
export const NOT_REACHABLE = 'IDE not reachable or refused'

/**
 * One request's limit: longer than the longest wait the IDE holds a request (25 s) plus overhead, shorter than the 30 s Claude
 * Code allows one request of a mod (findings §17), so the connector gives up first and says so. The fetch is then abandoned,
 * not cancelled (`$.http.fetch` takes no signal): the IDE may still finish the request, and its answer is ignored.
 */
export const REQUEST_TIMEOUT_MS = 28_000

/** The path characters the IDE accepts and `fetch` sends unchanged: a `<job>` left in a path would be percent-encoded after signing. */
const PATH = /^\/[A-Za-z0-9._~/-]*$/

/** `not-reachable`: no answer, or one that is not signed for our request (never acted on, never retried). `refused`: the connector refused. */
export type LinkErrorKind = 'not-reachable' | 'refused'

export class LinkError extends Error {
  readonly kind: LinkErrorKind

  constructor(message: string, kind: LinkErrorKind = 'refused') {
    super(message)
    this.name = 'LinkError'
    this.kind = kind
  }
}

function notReachable(): LinkError {
  return new LinkError(NOT_REACHABLE, 'not-reachable')
}

export class Link {
  readonly io: Io
  readonly run: RunInfo
  readonly session: string
  readonly ide: string
  private readonly token: Uint8Array

  constructor(io: Io, run: RunInfo, session: string) {
    this.io = io
    this.run = run
    this.session = session
    this.ide = run.ide.name
    this.token = hexToBytes(run.token)
  }

  /**
   * POSTs `body` as JSON to `path` and returns the IDE's signed answer. Throws a `not-reachable` LinkError when the host is not
   * loopback, the request fails or times out, or the answer's signature is missing, wrong, or for another nonce; the request
   * is never sent again. A path that is not plain (a placeholder left in it) is refused before anything is signed.
   */
  async call(path: string, body: unknown): Promise<{ status: number; json: unknown }> {
    if (!isLoopbackHost(this.run.host) || !Number.isInteger(this.run.port) || this.run.port < 1 || this.run.port > 65535) throw notReachable()
    if (!PATH.test(path) || path.split('/').some((c) => c === '.' || c === '..')) throw new LinkError('refused: not a plain request path')
    if (this.session === '') throw new LinkError('refused: no session id')
    const text = JSON.stringify(body ?? {})
    const nonce = bytesToHex(this.io.random(16))
    // Epoch milliseconds, digits only.
    const time = Math.trunc(await this.io.now())
    const signature = await requestMac(this.io, this.token, 'POST', path, nonce, time, text)
    const headers: Record<string, string> = {
      'Content-Type': 'application/json; charset=utf-8',
      'X-Monet-Nonce': nonce,
      'X-Monet-Time': String(time),
      'X-Monet-Session': this.session,
      'X-Monet-Signature': signature,
    }
    const reply = await this.send(`http://${this.run.host}:${this.run.port}${path}`, { method: 'POST', headers, body: text })
    const lower: Record<string, string> = {}
    for (const [k, v] of Object.entries(reply.headers)) lower[k.toLowerCase()] = v
    const answerNonce = lower['x-monet-nonce']
    const answerSignature = lower['x-monet-signature']
    if (answerNonce !== nonce || answerSignature === undefined || answerSignature === '') throw notReachable()
    const expected = await responseMac(this.io, this.token, nonce, reply.status, reply.text)
    if (!equalsConstantTime(expected, answerSignature.toLowerCase())) throw notReachable()
    try {
      return { status: reply.status, json: reply.text === '' ? null : JSON.parse(reply.text) }
    } catch {
      throw new LinkError('the IDE sent an answer that is not JSON')
    }
  }

  /** One fetch, abandoned (not cancelled) after REQUEST_TIMEOUT_MS. */
  private async send(url: string, init: { method: string; headers: Record<string, string>; body: string }): Promise<IoReply> {
    const stop = new AbortController()
    const timeout = this.io.sleep(REQUEST_TIMEOUT_MS, stop.signal).then(
      () => { throw notReachable() },
      () => new Promise<never>(() => {}),
    )
    try {
      return await Promise.race([this.io.fetch(url, init), timeout])
    } catch {
      throw notReachable()
    } finally {
      stop.abort()
    }
  }
}

/** `waiting`: the versions fit, and the link still waits for the person to allow it in the IDE. */
export type VersionCheck = { fits: boolean; waiting?: true; olderHalf?: 'IDE plugin' | 'Claude plugin'; text: string }

/**
 * The session's first request (spec §7.4): `POST /v1/state` with our versions. On a mismatch says which half is older and the
 * one action that fixes it; `olderHalf` is the IDE's when it says, else the side with the lower protocol.
 */
export async function checkVersions(link: Link, ours: { protocol: number; pluginVersion: string }): Promise<VersionCheck> {
  const { status, json } = await link.call('/v1/state', ours)
  const a = (json ?? {}) as Record<string, unknown>
  const ide = a.ide as Record<string, unknown> | undefined
  const ideName = typeof ide?.name === 'string' ? ide.name : link.ide
  if (status !== 200 || typeof a.protocol !== 'number') return { fits: false, text: `Monet: ${ideName} gave no link state (status ${status}).` }
  const theirs = { protocol: a.protocol }
  if (versionFits(ours, theirs)) {
    if (a.link === 'waiting for approval in the IDE') return { fits: true, waiting: true, text: linkOffText('waiting', ideName) }
    return { fits: true, text: `Monet: linked to ${typeof ide?.version === 'string' ? `${ideName} ${ide.version}` : ideLabel(link.run)}.` }
  }
  const said = a.olderHalf === 'IDE plugin' || a.olderHalf === 'Claude plugin' ? a.olderHalf : undefined
  const olderHalf = said ?? (ours.protocol < theirs.protocol ? 'Claude plugin' : 'IDE plugin')
  const versions = `(Claude plugin ${ours.pluginVersion}, protocol ${ours.protocol}; IDE plugin ${typeof a.pluginVersion === 'string' ? a.pluginVersion : '?'}, protocol ${theirs.protocol})`
  const text = olderHalf === 'IDE plugin'
    ? `Monet: the IDE plugin in ${ideName} is older than the Claude plugin ${versions}: install the newer IDE plugin from disk (Settings | Plugins | Install Plugin from Disk), then restart ${ideName}.`
    : `Monet: the Claude plugin is older than the IDE plugin in ${ideName} ${versions}: click Update Claude plugin in ${ideName}, then run /reload-plugins.`
  return { fits: false, olderHalf, text }
}
