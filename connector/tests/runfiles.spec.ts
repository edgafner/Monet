import { describe, test, after } from 'node:test'; import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pickIde, readRunFiles, type RunInfo } from '../../claude-plugin/hooks/lib/runfiles.ts'
import { fakeIo, runInfo } from './fake-io.ts'

const tmp = mkdtempSync(join(tmpdir(), 'monet-runfiles-'))
after(() => rmSync(tmp, { recursive: true, force: true }))

function ide(pid: number, startedAt: number, projects: string[], extra: Partial<RunInfo> = {}): RunInfo {
  const base = runInfo()
  return { ...base, ...extra, projects, ide: { ...base.ide, pid, startedAt, name: `IDE ${pid}` } }
}

function writeRun(root: string, run: RunInfo | string, name?: string): void {
  const text = typeof run === 'string' ? run : JSON.stringify(run, null, 2)
  writeFileSync(join(root, 'run', name ?? `ide-${(run as RunInfo).ide.pid}.json`), text, { mode: 0o600 })
}

describe('runfiles', () => {
  test('picks the IDE that has the session folder open, else the newest', async () => {
    const root = join(tmp, 'pick')
    mkdirSync(join(root, 'run'), { recursive: true })
    writeRun(root, ide(1, 100, ['/work/a']))
    writeRun(root, ide(2, 300, ['/work/b']))
    writeRun(root, ide(3, 200, ['/work/a', '/work/c']))
    writeRun(root, 'not json', 'ide-9.json')
    writeRun(root, JSON.stringify({ protocol: 1 }), 'ide-8.json')
    writeRun(root, ide(7, 999, ['/work/a']), 'notes.json')
    symlinkSync(join(root, 'run', 'ide-1.json'), join(root, 'run', 'ide-6.json'))
    mkdirSync(join(root, 'run', 'ide-5.json'))

    const runs = await readRunFiles(fakeIo(() => 'hang'), root)
    assert.deepEqual(runs.map((r) => r.ide.pid).sort(), [1, 2, 3])

    const one = pickIde(runs, '/work/b')
    assert.equal(one.chosen?.ide.pid, 2)
    // A subfolder of an open project counts; a trailing separator does not matter.
    assert.equal(pickIde(runs, '/work/b/src/').chosen?.ide.pid, 2)
    // A sibling whose name only starts the same is not inside.
    assert.equal(pickIde(runs, '/work/bb').chosen?.ide.pid, 2) // newest overall, not because of /work/b
    assert.match(pickIde(runs, '/work/bb').reason, /started last/)

    const two = pickIde(runs, '/work/a')
    assert.equal(two.chosen?.ide.pid, 3, 'of the two with /work/a open, the one started last')
    assert.match(two.reason, /IDE 3/)
    assert.match(two.reason, /started last/)

    const none = pickIde(runs, '/elsewhere')
    assert.equal(none.chosen?.ide.pid, 2, 'no IDE has the folder open: the newest')
    assert.match(none.reason, /IDE 2/)

    const empty = pickIde([], '/work/a')
    assert.equal(empty.chosen, undefined)
    assert.ok(empty.reason.length > 0)

    // No run folder at all: no IDE, no error.
    assert.deepEqual(await readRunFiles(fakeIo(() => 'hang'), join(tmp, 'absent')), [])
  })

  test('ignores run files with a non-loopback host', async () => {
    const root = join(tmp, 'hosts')
    mkdirSync(join(root, 'run'), { recursive: true })
    writeRun(root, ide(1, 100, ['/p']))
    writeRun(root, ide(2, 900, ['/p'], { host: '10.0.0.5' }))
    writeRun(root, ide(3, 901, ['/p'], { host: 'example.com' }))
    writeRun(root, ide(4, 902, ['/p'], { host: '127.0.0.1.example.com' }))
    writeRun(root, ide(5, 903, ['/p'], { host: '0.0.0.0' }))
    writeRun(root, ide(6, 904, ['/p'], { host: '127.0.0.1', port: 70000 }))
    writeRun(root, ide(7, 905, ['/p'], { token: 'short' }))
    const runs = await readRunFiles(fakeIo(() => 'hang'), root)
    assert.deepEqual(runs.map((r) => r.ide.pid), [1])
    assert.equal(pickIde(runs, '/p').chosen?.ide.pid, 1)
  })
})
