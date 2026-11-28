// Mod tests for `claude plugin test claude-plugin` (not shipped). The kit answers nothing by itself (findings §18.13): each test
// stands in for the engine with `on(…)` hooks beneath the plugin, answering `$.fs.*`, `$.http.fetch`, `$.process.run` and the
// session nouns from memory. The `http.fetch` stub is a fake IDE: it checks each request's signature and signs its answers
// with the token of connector/contract/signing.json (connector/tests/link.spec.ts checks the two stay equal).
import type { On, ToolCallResult } from 'claude-code'
import { type Engine, expect, mock, test } from 'claude-code/testing'
import type { Io } from './lib/io.ts'
import { equalsConstantTime, hexToBytes, requestMac, responseMac } from './lib/sign.ts'
import { linkOffText } from './lib/texts.ts'

/** The token of connector/contract/signing.json. */
const TOKEN = '000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f'
const HOME = '/home/tester'
const PRIVATE = `${HOME}/Library/Application Support/Monet`
const WORK = `${HOME}/.monet`
const PROJECT = '/work/project'
const SESSION = 'b6f0c8de-0000-4000-8000-000000000001'
const T0 = 1_790_000_000_000
const PORT = 63_001
const PREFIX = 'mcp__monet__'

/** The names of claude-plugin/tools.json (connector/tests/link.spec.ts checks they match), each with a stand-in schema. */
const TOOL_NAMES = ['customization_list', 'customization_create', 'customization_apply', 'customization_set_enabled', 'customization_remove', 'customization_errors']
const TOOLS_JSON = JSON.stringify({
  protocol: 1,
  tools: TOOL_NAMES.map((name) => ({ name, description: `The ${name} tool.`, inputSchema: { type: 'object', properties: {}, additionalProperties: false } })),
})
const PLUGIN_JSON = JSON.stringify({ name: 'monet', version: '1.0.0-SNAPSHOT' })

const RUN_FILE = JSON.stringify({
  protocol: 1,
  host: '127.0.0.1',
  port: PORT,
  token: TOKEN,
  ide: { name: 'IntelliJ IDEA', version: '2026.3.1', build: 'IU-263.8311.100', pid: 4242, startedAt: T0 - 60_000, configDir: '/cfg', pluginsDir: '/plugins' },
  pluginVersion: '1.0.0-SNAPSHOT',
  projects: [PROJECT],
})

// Only `sha256` is used by sign.ts's MACs.
const cryptoIo = { sha256: async (d: Uint8Array) => new Uint8Array(await crypto.subtle.digest('SHA-256', new Uint8Array(d))) } as unknown as Io

type Answer = { status: number; body: unknown }
type Seen = { path: string; headers: Record<string, string>; body: string; signedOk: boolean }

type WorldOptions = {
  version?: string
  runFile?: boolean
  home?: boolean
  statThrows?: boolean
  addDir?: 'resolves' | 'rejects'
  ide?: (path: string, body: unknown) => Answer
}

/** The engine beneath the plugin: a fake file system, a fake IDE, the session's nouns. Returns what the stubs saw. */
function world(on: On, o: WorldOptions = {}) {
  const files = new Map<string, string>()
  const dirs = new Set<string>(['/', '/home', HOME, `${HOME}/Library`, `${HOME}/Library/Application Support`, PRIVATE, WORK, '/work', PROJECT])
  if (o.runFile !== false) {
    dirs.add(`${PRIVATE}/run`)
    files.set(`${PRIVATE}/run/ide-4242.json`, RUN_FILE)
  }
  const registered: Record<string, unknown>[] = []
  const commands: Record<string, unknown>[] = []
  const addDirs: string[] = []
  const requests: Seen[] = []
  const toasts: string[] = []
  const trim = (p: string) => (p.length > 1 ? p.replace(/\/+$/, '') : p)
  const missing = (what: string, p: string) => ({ deny: `${what} ${p} failed: ENOENT` })

  on('session.start', (_, e) => ({ cwd: e.cwd }))
  on('tool.register', (_, e) => {
    registered.push(e as unknown as Record<string, unknown>)
    return { value: { tool: `${PREFIX}${e.name}` } }
  })
  on('command.register', (_, e) => {
    commands.push(e as unknown as Record<string, unknown>)
    return { value: { command: e.name } }
  })
  on('session.version', () => ({ value: { version: o.version ?? '2.1.332' } }))
  on('session.id', () => ({ value: SESSION }))
  on('session.cwd', () => ({ value: PROJECT }))
  // Answers `$.env.get` from the options, so a test can take HOME away halfway.
  on('env.get', (_, e) => ({ value: e.name === 'HOME' && o.home !== false ? HOME : undefined }))
  mock.clock(on, { now: T0 })
  on('process.run', (_, e) => ({
    value: { exitCode: 0, stdout: e.argv.join(' ') === 'uname -s' ? 'Darwin\n' : '', stderr: '', isStdoutTruncated: false, isStderrTruncated: false },
  }))
  on('fs.read', (_, e) => {
    if (e.path.endsWith('/tools.json')) return { value: TOOLS_JSON }
    if (e.path.endsWith('/.claude-plugin/plugin.json')) return { value: PLUGIN_JSON }
    const text = files.get(e.path)
    return text === undefined ? missing('read', e.path) : { value: text }
  })
  on('fs.list', (_, e) => {
    const d = trim(e.path)
    if (!dirs.has(d)) return missing('list', e.path)
    const names = [...files.keys(), ...dirs].filter((p) => p !== d && p.startsWith(`${d}/`) && !p.slice(d.length + 1).includes('/'))
    return { value: names.map((p) => ({ name: p.slice(d.length + 1), kind: files.has(p) ? 'file' : 'dir', size: 0, mtimeMs: 0, isLink: false })) }
  })
  on('fs.exists', (_, e) => ({ value: files.has(trim(e.path)) || dirs.has(trim(e.path)) }))
  on('fs.stat', (_, e) => {
    if (o.statThrows) throw new Error('the disk is gone')
    const p = trim(e.path)
    if (!files.has(p) && !dirs.has(p)) return missing('stat', e.path)
    return { value: { kind: files.has(p) ? 'file' : 'dir', size: 0, mtimeMs: 0, isLink: false, realPath: e.resolve ? p : undefined } }
  })
  on('http.fetch', async (_, e) => {
    const url = new URL(e.url)
    const headers: Record<string, string> = {}
    for (const [k, v] of Object.entries(e.init?.headers ?? {})) headers[k.toLowerCase()] = v
    const body = typeof e.init?.body === 'string' ? e.init.body : ''
    const nonce = headers['x-monet-nonce'] ?? ''
    const expected = await requestMac(cryptoIo, hexToBytes(TOKEN), e.init?.method ?? 'GET', url.pathname, nonce, Number(headers['x-monet-time']), body)
    const signedOk = url.hostname === '127.0.0.1' && url.port === String(PORT) && equalsConstantTime(expected, headers['x-monet-signature'] ?? '')
    requests.push({ path: url.pathname, headers, body, signedOk })
    const answer: Answer = !signedOk
      ? { status: 401, body: { error: 'refused' } }
      : (o.ide ?? defaultIde)(url.pathname, body === '' ? {} : JSON.parse(body))
    const text = JSON.stringify(answer.body)
    const signature = await responseMac(cryptoIo, hexToBytes(TOKEN), nonce, answer.status, text)
    return { value: { status: answer.status, ok: answer.status < 400, headers: { 'x-monet-nonce': nonce, 'x-monet-signature': signature }, text } }
  })
  on('ui.toast', (_, e) => {
    toasts.push(JSON.stringify(e))
    return { value: undefined }
  })
  on('turn.complete', () => ({ text: '' }))
  on('classic.DirectoryAdded', () => ({}))
  on('command.run', (_, e) => {
    addDirs.push(`${e.command} ${e.args}`)
    return o.addDir === 'rejects' ? { deny: 'command.run: nothing can be drawn here' } : { text: '' }
  })
  return { registered, commands, addDirs, requests, toasts, options: o }
}

function defaultIde(path: string, _body: unknown): Answer {
  if (path === '/v1/state') {
    return { status: 200, body: { link: 'allowed', protocol: 1, pluginVersion: '1.0.0-SNAPSHOT', ide: { name: 'IntelliJ IDEA', version: '2026.3.1', build: 'IU-263.8311.100' } } }
  }
  if (path === '/v1/tools/customization_list') return { status: 200, body: { customizations: [] } }
  return { status: 404, body: { error: `no route ${path}` } }
}

const start = ($: Engine, isInteractive = true) => $.session.start({ cwd: PROJECT, surface: isInteractive ? 'terminal' : null, isInteractive })

/** What the model reads of a call: the deny text, the error text, or the result. */
function said(r: ToolCallResult): string {
  if (r.deny !== undefined) return r.deny
  if (r.isError === true) return r.text ?? String(r.result)
  return typeof r.result === 'string' ? r.result : JSON.stringify(r.result)
}

const turnEnds = ($: Engine) =>
  $.turn.complete({ reason: 'answer', answer: 'done', durationMs: 1, isAborted: false, turnId: `t${Math.random()}` })

test('registers every tool upfront', async ($, on) => {
  const w = world(on)
  await start($)
  expect(w.registered.map((t) => t.name)).toEqual(TOOL_NAMES)
  for (const t of w.registered) {
    expect(t.isDeferred).toBe(false)
    expect(t.description).toBe(`The ${String(t.name)} tool.`)
    expect(t.inputSchema).toEqual({ type: 'object', properties: {}, additionalProperties: false })
  }
})

test('tool.run matcher reaches customization_list', async ($, on) => {
  const w = world(on)
  await start($)
  const r = await $.tool.call({ tool: `${PREFIX}customization_list` })
  expect(JSON.parse(said(r))).toEqual({ customizations: [] })
  // The session's first request checks the versions; then the tool itself, once, with only the tool's own input.
  expect(w.requests.map((q) => q.path)).toEqual(['/v1/state', '/v1/tools/customization_list'])
  expect(w.requests.every((q) => q.signedOk)).toBe(true)
  expect(JSON.parse(w.requests[1]?.body ?? 'null')).toEqual({})
  expect(w.requests[1]?.headers['x-monet-session']).toBe(SESSION)
  expect(w.requests[1]?.headers['x-monet-time']).toBe(String(T0))
  // A second call does not check the versions again.
  await $.tool.call({ tool: `${PREFIX}customization_list` })
  expect(w.requests.map((q) => q.path)).toEqual(['/v1/state', '/v1/tools/customization_list', '/v1/tools/customization_list'])
  // One short notice the first time the session links.
  expect(w.toasts.length).toBe(1)
  expect(w.toasts[0]).toContain('linked to IntelliJ IDEA 2026.3.1')
})

test('tool.call for our tools passes through', async ($, on) => {
  const w = world(on)
  const checked: string[] = []
  let decision: 'allow' | 'deny' = 'allow'
  // The permission check (tool.check, beneath every plugin): an answer at tool.call would skip it ("serves the tool too, and
  // skips the permission check"), so reaching it shows the mod's tool.call layer passed the call on without answering.
  on('tool.check', (_, e) => {
    checked.push(String(e.tool))
    return { decision, reason: 'the person said no' }
  })
  await start($)
  const r = await $.tool.call({ tool: `${PREFIX}customization_list` })
  expect(checked).toEqual([`${PREFIX}customization_list`])
  expect(JSON.parse(said(r))).toEqual({ customizations: [] })
  expect(w.requests.filter((q) => q.path === '/v1/tools/customization_list').length).toBe(1)
  // A refused permission check means the IDE is never asked.
  decision = 'deny'
  const refused = await $.tool.call({ tool: `${PREFIX}customization_list` })
  expect(said(refused)).toContain('the person said no')
  expect(w.requests.filter((q) => q.path === '/v1/tools/customization_list').length).toBe(1)
})

test('denies each file tool in the private folder', async ($, on) => {
  world(on)
  const passed: string[] = []
  on('tool.call', (_, e) => {
    passed.push(String(e.tool))
    return { result: 'ran' }
  })
  await start($)
  const runFile = `${PRIVATE}/run/ide-4242.json`
  // Grep and Glob may be absent from a build's tool table: the calls are sent as plain events, assuming nothing about it.
  const calls: Record<string, unknown>[] = [
    { tool: 'Read', file_path: runFile },
    { tool: 'Write', file_path: runFile, content: 'x' },
    { tool: 'Edit', file_path: runFile, old_string: 'a', new_string: 'b' },
    { tool: 'NotebookEdit', notebook_path: `${PRIVATE}/run/n.ipynb`, new_source: '' },
    { tool: 'Grep', pattern: 'token', path: PRIVATE },
    { tool: 'Glob', pattern: '*.json', path: `${PRIVATE}/run` },
    { tool: 'Read', file_path: '~/Library/Application Support/Monet/run/ide-4242.json' },
    { tool: 'Grep', pattern: 'token', path: '../../home/tester/Library/Application Support/Monet' },
  ]
  for (const call of calls) {
    const r = await $.tool.call(call as never)
    expect(said(r)).toContain('private folder')
  }
  expect(passed).toEqual([])
  // Outside the private folder the call goes on.
  for (const call of [{ tool: 'Read', file_path: `${WORK}/customizations/a/plugin.xml` }, { tool: 'Grep', pattern: 'x' }]) {
    expect(said(await $.tool.call(call as never))).toBe('ran')
  }
  expect(passed).toEqual(['Read', 'Grep'])
})

test('denies a Write to a not-yet-existing file in the private folder', async ($, on) => {
  world(on, { runFile: false })
  const passed: string[] = []
  on('tool.call', (_, e) => {
    passed.push(String(e.tool))
    return { result: 'ran' }
  })
  await start($)
  const r = await $.tool.call({ tool: 'Write', file_path: `${PRIVATE}/run/new/ide-1.json`, content: '{}' } as never)
  expect(said(r)).toContain('private folder')
  expect(said(await $.tool.call({ tool: 'Write', file_path: `${WORK}/customizations/a/new.kt`, content: '' } as never))).toBe('ran')
  expect(passed).toEqual(['Write'])
})

test('a guard that throws denies', async ($, on) => {
  const w = world(on, { statThrows: true })
  const passed: string[] = []
  on('tool.call', (_, e) => {
    passed.push(String(e.tool))
    return { result: 'ran' }
  })
  await start($)
  // `$.fs.stat` throws: where the path leads cannot be told, so it is refused, and the text does not claim the private folder.
  const r = await $.tool.call({ tool: 'Read', file_path: `${WORK}/a.kt` } as never)
  expect(r.deny ?? r.text).toContain('outside what Monet allows')
  // No HOME (a new session, so nothing is remembered): the guard throws, and its catch refuses before the tool runs.
  w.options.statThrows = false
  w.options.home = false
  await start($)
  const t = await $.tool.call({ tool: 'Read', file_path: `${WORK}/a.kt` } as never)
  expect(t.deny ?? t.text).toContain('Monet: the private-folder guard failed')
  expect(passed).toEqual([])
})

test('link off → plain explanation', async ($, on) => {
  const w = world(on, { runFile: false })
  await start($)
  const r = await $.tool.call({ tool: `${PREFIX}customization_list` })
  expect(said(r)).toBe(linkOffText('no-ide'))
  expect(w.requests).toEqual([])
})

test('older Claude Code → says the minimum', async ($, on) => {
  const w = world(on, { version: '2.1.327' })
  await start($)
  const r = await $.tool.call({ tool: `${PREFIX}customization_list` })
  expect(said(r)).toContain('2.1.328')
  expect(said(r)).toContain('2.1.327')
  expect(w.requests).toEqual([])
  const c = await $.command.run({ command: 'monet', args: '' } as never)
  expect(c.text).toContain('2.1.328')
})

test('work folder offer once per session', async ($, on) => {
  const w = world(on, { addDir: 'rejects' })
  await start($)
  // Nothing is offered before the session works on a customization.
  await turnEnds($)
  expect(w.addDirs).toEqual([])
  expect(said(await $.tool.call({ tool: `${PREFIX}customization_list` }))).not.toContain('/add-dir')
  // Started from turn.complete (it rejects inside tool.run), with the absolute work folder; it rejects here (nothing drawn).
  await turnEnds($)
  expect(w.addDirs).toEqual([`add-dir ${WORK}`])
  const after = said(await $.tool.call({ tool: `${PREFIX}customization_list` }))
  expect(after).toContain('type `/add-dir ~/.monet`')
  await turnEnds($)
  expect(w.addDirs).toEqual([`add-dir ${WORK}`])
  expect(said(await $.tool.call({ tool: `${PREFIX}customization_list` }))).not.toContain('/add-dir')

  // A new session: the person adds the folder (classic.DirectoryAdded): no /add-dir text afterwards.
  await start($)
  await $.tool.call({ tool: `${PREFIX}customization_list` })
  await turnEnds($)
  expect(w.addDirs).toEqual([`add-dir ${WORK}`, `add-dir ${WORK}`])
  await $.classic.DirectoryAdded({ directory: WORK, source: 'slash_command' })
  expect(said(await $.tool.call({ tool: `${PREFIX}customization_list` }))).not.toContain('/add-dir')

  // Where nothing can be drawn (claude -p) nothing is started: the answer says to type it.
  await start($, false)
  expect(said(await $.tool.call({ tool: `${PREFIX}customization_list` }))).toContain('type `/add-dir ~/.monet`')
  await turnEnds($)
  expect(w.addDirs.length).toBe(2)
})

test('the connect command registers by name', async ($, on) => {
  const w = world(on)
  await start($)
  expect(w.commands.map((c) => c.name)).toEqual(['monet'])
  expect(typeof w.commands[0]?.description).toBe('string')
  expect(typeof w.commands[0]?.argumentHint).toBe('string')
  const c = await $.command.run({ command: 'monet', args: '' } as never)
  expect(c.text).toContain('IntelliJ IDEA 2026.3.1')
  expect(c.text).toContain('linked')
})
