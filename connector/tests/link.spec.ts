import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import { checkVersions, Link, LinkError } from '../../claude-plugin/hooks/lib/link.ts'
import { ANSWER_PATH_KEYS, callTool } from '../../claude-plugin/hooks/lib/wait.ts'
import { CONTRACT_DIR, fakeIde, fakeIo, nodeResponseMac, OTHER_TOKEN_HEX, readJson, runInfo, TOKEN_HEX, TOOLS_JSON, WORK_FOLDER, type FakeHandler, type FakeIo } from './fake-io.ts'

const run = runInfo()
const DONE = { job: 'job-1', state: 'done', report: { outcome: 'LOADED', id: 'x' } }

// ---- contract replay, by the rules of contract/placeholders.json ----

type Rule = { placeholder: string; keys: string[]; under?: string; inStrings?: string; inRequestPath: boolean }

function rules(): Rule[] {
  const doc = readJson(new URL('placeholders.json', CONTRACT_DIR))
  return doc.placeholders.map((r: any) => {
    const rule: Rule = { placeholder: r.placeholder, keys: r.keys ?? [], under: r.under, inStrings: r.inStrings, inRequestPath: r.inRequestPath === true }
    assert.ok(rule.keys.length > 0 || rule.inStrings, `${rule.placeholder}: a rule needs keys or inStrings`)
    assert.ok(!rule.inRequestPath || rule.keys.length > 0, `${rule.placeholder}: inRequestPath needs keys`)
    return rule
  })
}

/** The answer with the per-run values replaced; the first matching rule wins; an `under` rule only takes leaf values. */
function normalized(value: unknown, rs: Rule[], folders: Record<string, string[]>): unknown {
  const walk = (v: unknown, key: string | null, parentKey: string | null): unknown => {
    const leaf = v === null || typeof v !== 'object'
    const byKey = key === null ? undefined : rs.find((r) => r.keys.includes(key) && (r.under === undefined ? true : r.under === parentKey && leaf))
    if (byKey && v !== null) return byKey.placeholder
    if (Array.isArray(v)) return v.map((x) => walk(x, null, null))
    if (v !== null && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, walk(x, k, key)]))
    if (typeof v === 'string') {
      let text = v
      for (const r of rs) if (r.inStrings) for (const s of folders[r.inStrings] ?? assert.fail(`unknown folder ${r.inStrings}`)) text = text.split(s).join(r.placeholder)
      return text
    }
    return v
  }
  return walk(value, null, null)
}

/** The last string value of `key` in `v`, depth first (as the Kotlin replay reads it). */
function lastValueOf(v: unknown, key: string): string | undefined {
  if (Array.isArray(v)) return v.map((x) => lastValueOf(x, key)).filter((x) => x !== undefined).at(-1)
  if (v !== null && typeof v === 'object') {
    return Object.entries(v).map(([k, x]) => lastValueOf(x, key) ?? (k === key && typeof x === 'string' ? x : undefined)).filter((x) => x !== undefined).at(-1)
  }
  return undefined
}

const WORK = '/fake-home/.monet'
const CONCRETE: Record<string, string> = {
  '<job>': 'job-0f3c2a1e-0000-4000-8000-00000000abcd',
  '<work>': WORK,
  '<name>': 'IntelliJ IDEA',
  '<version>': '2026.3.1',
  '<build>': 'IU-263.8311.100',
  '<pluginVersion>': '1.0.0',
  '<time>': '1790000000123',
  '<stack>': 'java.lang.IllegalStateException: boom\n\tat t.Say.run(Say.kt:3)',
}

/** The recorded body as a live IDE would send it: every placeholder spelled with a concrete value. */
function concrete(v: unknown): unknown {
  if (Array.isArray(v)) return v.map(concrete)
  if (v !== null && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, concrete(x)]))
  if (typeof v === 'string') {
    if (v === '<time>') return Number(CONCRETE['<time>'])
    let text = v
    for (const [p, c] of Object.entries(CONCRETE)) text = text.split(p).join(c)
    return text
  }
  return v
}

function contractFiles(): { name: string; doc: any }[] {
  const top = readdirSync(CONTRACT_DIR).filter((n) => n.endsWith('.json') && n !== 'placeholders.json' && n !== 'signing.json')
  const tools = readdirSync(new URL('tools/', CONTRACT_DIR)).filter((n) => n.endsWith('.json')).map((n) => `tools/${n}`)
  return [...top, ...tools].sort().map((name) => ({ name, doc: readJson(new URL(name, CONTRACT_DIR)) }))
}

async function replay(name: string, doc: any, rs: Rule[]): Promise<number> {
  // Each exchange, as recorded, after the earlier ones; one marked repeatWhileRunning first answers "running" twice.
  let step = 0
  let runningLeft = 0
  const io = fakeIo(fakeIde((seen, fio) => {
    const ex = doc.exchanges[step]
    assert.equal(seen.method, ex.request.method, `${name} #${step + 1} method`)
    assert.equal(seen.path, concrete(ex.request.path), `${name} #${step + 1}: <job> substituted before signing`)
    assert.deepEqual(seen.body, ex.request.body, `${name} #${step + 1}: body as recorded`)
    if (ex.repeatWhileRunning && runningLeft > 0) {
      runningLeft--
      fio.time += 25_000
      return { status: 200, body: { job: CONCRETE['<job>'], state: 'running' } }
    }
    return { status: ex.answer.status, body: concrete(ex.answer.body) }
  }))
  const link = new Link(io, run, 'session-1')
  const folders = { workFolder: [WORK] }
  const seenValues: Record<string, string> = {}
  for (step = 0; step < doc.exchanges.length; step++) {
    const ex = doc.exchanges[step]
    runningLeft = ex.repeatWhileRunning ? 2 : 0
    let path: string = ex.request.path
    for (const r of rs) if (r.inRequestPath && seenValues[r.placeholder] !== undefined) path = path.split(r.placeholder).join(seenValues[r.placeholder])
    const until = (await io.now()) + 120_000
    let reply = await link.call(path, ex.request.body)
    while (ex.repeatWhileRunning && reply.status === 200 && (reply.json as any)?.state === 'running' && (await io.now()) < until) {
      reply = await link.call(path, ex.request.body)
    }
    for (const r of rs) if (r.inRequestPath) { const v = lastValueOf(reply.json, r.keys[0]); if (v !== undefined) seenValues[r.placeholder] = v }
    assert.equal(reply.status, ex.answer.status, `${name} #${step + 1} status`)
    assert.deepEqual(normalized(reply.json, rs, folders), normalized(ex.answer.body, rs, folders), `${name} #${step + 1} answer`)
  }
  assert.equal(io.fetchCalls, doc.exchanges.length + doc.exchanges.filter((e: any) => e.repeatWhileRunning).length * 2, `${name}: one request per exchange (plus the repeats)`)
  return doc.exchanges.length
}

// ---- answers that must be refused ----

function signedBy(tokenHex: string, nonceOf: (sent: string) => string, body: unknown): FakeHandler {
  return (req) => {
    const sent = Object.entries(req.headers).find(([k]) => k.toLowerCase() === 'x-monet-nonce')![1]
    const nonce = nonceOf(sent)
    const text = JSON.stringify(body)
    return { status: 200, headers: { 'x-monet-nonce': nonce, 'x-monet-signature': nodeResponseMac(tokenHex, nonce, 200, text) }, text }
  }
}

const noSignature: FakeHandler = (req) => {
  const sent = Object.entries(req.headers).find(([k]) => k.toLowerCase() === 'x-monet-nonce')![1]
  return { status: 200, headers: { 'x-monet-nonce': sent }, text: JSON.stringify(DONE) }
}
const unsignedRefusal: FakeHandler = () => ({ status: 401, headers: {}, text: JSON.stringify({ error: 'signature invalid' }) })
const macUnderOtherToken = signedBy(OTHER_TOKEN_HEX, (n) => n, DONE)
const macForOtherNonce = signedBy(TOKEN_HEX, () => 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', DONE)
const rightNonceHeaderWrongMac: FakeHandler = (req) => {
  const sent = Object.entries(req.headers).find(([k]) => k.toLowerCase() === 'x-monet-nonce')![1]
  const text = JSON.stringify(DONE)
  return { status: 200, headers: { 'x-monet-nonce': sent, 'x-monet-signature': nodeResponseMac(TOKEN_HEX, 'other', 200, text) }, text }
}
const notConnected: FakeHandler = () => { throw new Error('ECONNREFUSED') }
const neverAnswers: FakeHandler = () => 'hang'

describe('link', () => {
  test('unsignedAnswerIsRefused', async () => {
    const deadline = 1_790_000_000_000 + 60_000
    for (const bad of [noSignature, macUnderOtherToken, macForOtherNonce, rightNonceHeaderWrongMac, unsignedRefusal, notConnected, neverAnswers]) {
      const io: FakeIo = fakeIo(bad)
      await assert.rejects(callTool(new Link(io, run, 's1'), 'customization_apply', { id: 'x' }, deadline, WORK_FOLDER), (e: unknown) => {
        assert.ok(e instanceof LinkError, String(e))
        assert.match(e.message, /IDE not reachable/)
        // Never the token or a signature in a message.
        assert.ok(!e.message.includes(TOKEN_HEX) && !/[0-9a-f]{64}/.test(e.message), e.message)
        return true
      })
      assert.equal(io.fetchCalls, 1, 'never retried')
    }
    // A request that never gets an answer is given up before Claude Code's 30 s cap, and after a 25 s wait plus overhead.
    const hung = fakeIo(neverAnswers)
    const start = hung.time
    await assert.rejects(new Link(hung, run, 's1').call('/v1/state', {}), /IDE not reachable/)
    assert.ok(hung.time - start > 26_000 && hung.time - start < 30_000, `timeout ${hung.time - start} ms`)

    // A run file host other than loopback is never contacted; a path that fetch would re-encode is never signed.
    const far = fakeIo(fakeIde(() => ({ status: 200, body: {} })))
    await assert.rejects(new Link(far, runInfo({ host: '192.168.1.2' }), 's1').call('/v1/state', {}), LinkError)
    await assert.rejects(new Link(far, run, 's1').call('/v1/jobs/<job>/wait', {}), LinkError)
    assert.equal(far.fetchCalls, 0)

    // The good case, for contrast: the headers the IDE expects, the time in epoch milliseconds, digits only.
    const good = fakeIde(() => ({ status: 200, body: DONE }))
    const ok = fakeIo(good)
    assert.deepEqual(await new Link(ok, run, 's1').call('/v1/state', { protocol: 1 }), { status: 200, json: DONE })
    const sent = ok.requests[0]
    assert.equal(sent.url, `http://127.0.0.1:${run.port}/v1/state`)
    assert.equal(sent.headers['X-Monet-Time'], String(ok.time))
    assert.match(sent.headers['X-Monet-Time'], /^[0-9]+$/)
    assert.equal(sent.headers['X-Monet-Session'], 's1')
    assert.equal(good.seen.length, 1)
    assert.deepEqual(good.refused, [])
  })

  test('version mismatch names the older half', async () => {
    const doc = readJson(new URL('version-mismatch.json', CONTRACT_DIR))
    const ex = doc.exchanges[0]
    const io = fakeIo(fakeIde(() => ({ status: ex.answer.status, body: concrete(ex.answer.body) })))
    const ours = ex.request.body as { protocol: number; pluginVersion: string }
    const r = await checkVersions(new Link(io, run, 's1'), ours)
    assert.equal(r.fits, false)
    assert.equal(r.olderHalf, 'IDE plugin')
    assert.match(r.text, /IDE plugin/)
    assert.match(r.text, /install the newer IDE plugin from disk/)
    assert.equal(io.requests.length, 1)
    assert.equal(new URL(io.requests[0].url).pathname, '/v1/state')
    assert.deepEqual(JSON.parse(io.requests[0].body), ours)

    // No olderHalf in the answer: the side with the lower protocol is older.
    const newer = fakeIo(fakeIde(() => ({ status: 200, body: { link: 'version mismatch', protocol: 3, pluginVersion: '2.0.0', ide: { name: 'IntelliJ IDEA', version: '2026.3.1', build: 'IU-263.1' } } })))
    const r2 = await checkVersions(new Link(newer, run, 's1'), ours)
    assert.equal(r2.fits, false)
    assert.equal(r2.olderHalf, 'Claude plugin')
    assert.match(r2.text, /Update Claude plugin in IntelliJ IDEA/)

    // Equal protocols fit.
    const same = fakeIo(fakeIde(() => ({ status: 200, body: { link: 'allowed', protocol: 2, pluginVersion: '9.9.9', ide: { name: 'IntelliJ IDEA', version: '2026.3.1', build: 'b' } } })))
    const r3 = await checkVersions(new Link(same, run, 's1'), ours)
    assert.equal(r3.fits, true)
    assert.equal(r3.olderHalf, undefined)
  })

  test('replays every per-tool contract pair', async () => {
    const rs = rules()
    // Every placeholder the definition names has a concrete value here, so a new one fails this test until it is handled.
    assert.deepEqual(rs.map((r) => r.placeholder).sort(), Object.keys(CONCRETE).sort())
    const files = contractFiles()
    const toolNames = readJson(TOOLS_JSON).tools.map((t: any) => t.name).sort()
    const perTool = files.filter((f) => f.name.startsWith('tools/'))
    assert.equal(perTool.length, toolNames.length, 'one contract file per tool in tools.json')
    assert.deepEqual(perTool.map((f) => f.name.slice('tools/'.length, -'.json'.length)).sort(), toolNames)
    // The mod test (claude-plugin/hooks/register.test.tsx; the kit has no file system) carries copies of the signing token and
    // the tool names, in tools.json's order: they must not drift.
    const modTest = readFileSync(new URL('../../claude-plugin/hooks/register.test.tsx', import.meta.url), 'utf8')
    assert.ok(modTest.includes(`const TOKEN = '${readJson(new URL('signing.json', CONTRACT_DIR)).token}'`), 'register.test.tsx carries the signing.json token')
    const names = /const TOOL_NAMES = (\[[^\]]*\])/.exec(modTest)?.[1] ?? assert.fail('register.test.tsx has no TOOL_NAMES')
    assert.deepEqual(JSON.parse(names.replace(/'/g, '"')), readJson(TOOLS_JSON).tools.map((t: any) => t.name), 'register.test.tsx TOOL_NAMES = tools.json')
    // The connector checks answer paths under ANSWER_PATH_KEYS only: no recorded answer may carry a path under any other key.
    const looksLikePath = (v: string) => v.startsWith('/') || v.startsWith('<work>') || v.startsWith('~/') || /^[A-Za-z]:[\\/]/.test(v)
    const pathKeys = new Set<string>()
    const walk = (v: unknown, key: string | null, where: string): void => {
      if (Array.isArray(v)) v.forEach((x) => walk(x, key, where))
      else if (v !== null && typeof v === 'object') for (const [k, x] of Object.entries(v)) walk(x, k, where)
      else if (typeof v === 'string' && looksLikePath(v)) {
        assert.ok(key !== null && ANSWER_PATH_KEYS.has(key), `${where}: a path under "${key}", which the answer-path check does not read`)
        pathKeys.add(key!)
      }
    }
    for (const f of files) f.doc.exchanges.forEach((e: any, i: number) => walk(e.answer.body, null, `${f.name} #${i + 1}`))
    assert.ok(pathKeys.has('sourcePath') && pathKeys.has('path'), `the contracts exercise the path keys: ${[...pathKeys]}`)

    let exchanges = 0
    for (const f of files) exchanges += await replay(f.name, f.doc, rs)
    assert.ok(files.some((f) => f.doc.exchanges.some((e: any) => e.repeatWhileRunning)), 'at least one repeatWhileRunning exchange replayed')
    assert.ok(exchanges >= files.length)
  })
})
