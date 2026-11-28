import { describe, test, after } from 'node:test'; import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pickIde, readRunFiles, type RunInfo } from '../../claude-plugin/hooks/lib/runfiles.ts'
import { fakeIo, runInfo } from './fake-io.ts'
import type { OsFamily } from '../../claude-plugin/hooks/lib/paths.ts'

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

    const io = fakeIo(() => 'hang')
    const runs = await readRunFiles(io, root)
    assert.deepEqual(runs.map((r) => r.ide.pid).sort(), [1, 2, 3])
    const pick = (dir: string, os: OsFamily = 'linux') => pickIde(io, runs, dir, os)

    const one = await pick('/work/b')
    assert.equal(one.chosen?.ide.pid, 2)
    // A subfolder of an open project counts; a trailing separator does not matter.
    assert.equal((await pick('/work/b/src/')).chosen?.ide.pid, 2)
    // A sibling whose name only starts the same is not inside.
    assert.equal((await pick('/work/bb')).chosen?.ide.pid, 2) // newest overall, not because of /work/b
    assert.match((await pick('/work/bb')).reason, /no IDE has this folder open/)

    const two = await pick('/work/a')
    assert.equal(two.chosen?.ide.pid, 3, 'of the two with /work/a open, the one started last')
    assert.match(two.reason, /IDE 3/)
    assert.match(two.reason, /started last/)
    // Best first: the ones with the folder open (newest first), then the others (newest first); the mod tries them in turn.
    assert.deepEqual(two.candidates.map((r) => r.ide.pid), [3, 1, 2])

    const none = await pick('/elsewhere')
    assert.equal(none.chosen?.ide.pid, 2, 'no IDE has the folder open: the newest')
    assert.deepEqual(none.candidates.map((r) => r.ide.pid), [2, 3, 1])
    assert.match(none.reason, /IDE 2/)

    const empty = await pickIde(io, [], '/work/a', 'linux')
    assert.equal(empty.chosen, undefined)
    assert.deepEqual(empty.candidates, [])
    assert.ok(empty.reason.length > 0)

    // Real locations: a session folder reached through a link matches the project it leads to; case counts only on linux.
    const proj = join(tmp, 'Proj')
    mkdirSync(join(proj, 'src'), { recursive: true })
    symlinkSync(proj, join(tmp, 'via-link'))
    const real = [ide(11, 100, [proj]), ide(12, 200, ['/somewhere/else'])]
    assert.equal((await pickIde(io, real, join(tmp, 'via-link', 'src'), 'linux')).chosen?.ide.pid, 11, 'through a link')
    const linked = [ide(13, 100, [join(tmp, 'via-link')]), ide(14, 200, ['/somewhere/else'])]
    assert.equal((await pickIde(io, linked, join(proj, 'src'), 'linux')).chosen?.ide.pid, 13, 'a project folder given as a link')
    const spelled = [ide(15, 100, ['/Work/Case']), ide(16, 200, ['/other'])]
    assert.equal((await pickIde(io, spelled, '/work/case/x', 'mac')).chosen?.ide.pid, 15, 'case-insensitive on mac')
    assert.equal((await pickIde(io, spelled, '/work/case/x', 'windows')).chosen?.ide.pid, 15, 'case-insensitive on windows')
    assert.equal((await pickIde(io, spelled, '/work/case/x', 'linux')).chosen?.ide.pid, 16, 'case-sensitive on linux')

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
    assert.equal((await pickIde(fakeIo(() => 'hang'), runs, '/p', 'linux')).chosen?.ide.pid, 1)
  })
})
