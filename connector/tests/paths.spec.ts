import { describe, test, after } from 'node:test'; import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { answerPathAllowed, osFamily, privateRoot, realPath, workRoot, type OsFamily } from '../../claude-plugin/hooks/lib/paths.ts'
import { Link, LinkError } from '../../claude-plugin/hooks/lib/link.ts'
import { callTool } from '../../claude-plugin/hooks/lib/wait.ts'
import { fakeIde, fakeIo, runInfo } from './fake-io.ts'

const tmp = mkdtempSync(join(tmpdir(), 'monet-paths-'))
after(() => rmSync(tmp, { recursive: true, force: true }))
const here: OsFamily = process.platform === 'darwin' ? 'mac' : process.platform === 'win32' ? 'windows' : 'linux'

describe('paths', () => {
  test('os names map to one family', () => {
    for (const [n, f] of [['Darwin', 'mac'], ['darwin', 'mac'], ['Mac OS X', 'mac'], ['Linux', 'linux'], ['linux', 'linux'], ['win32', 'windows'], ['Windows 11', 'windows'], ['MINGW64_NT-10.0-22631', 'windows'], ['MSYS_NT-10.0', 'windows'], ['CYGWIN_NT-10.0', 'windows']] as const) {
      assert.equal(osFamily(n), f, n)
    }
    assert.equal(osFamily('FreeBSD'), 'linux')
    // The private folder per family, as MonetPaths.privateRootFor (Task 5).
    assert.equal(privateRoot('mac', {}, '/Users/u'), '/Users/u/Library/Application Support/Monet')
    assert.equal(privateRoot('linux', {}, '/home/u'), '/home/u/.local/share/monet')
    assert.equal(privateRoot('linux', { XDG_DATA_HOME: '/data' }, '/home/u'), '/data/monet')
    assert.equal(privateRoot('linux', { XDG_DATA_HOME: '  ' }, '/home/u'), '/home/u/.local/share/monet')
    assert.equal(privateRoot('windows', { APPDATA: 'C:\\Users\\u\\AppData\\Roaming' }, 'C:\\Users\\u'), 'C:\\Users\\u\\AppData\\Roaming\\Monet')
    assert.equal(privateRoot('windows', {}, 'C:\\Users\\u'), 'C:\\Users\\u\\AppData\\Roaming\\Monet')
    assert.equal(workRoot('mac', '/Users/u'), '/Users/u/.monet')
    assert.equal(workRoot('windows', 'C:\\Users\\u'), 'C:\\Users\\u\\.monet')
  })

  test('answer paths outside the work folder are refused', async () => {
    const work = join(tmp, 'home', '.monet')
    const outside = join(tmp, 'outside')
    mkdirSync(join(work, 'customizations', 'a', 'src'), { recursive: true })
    mkdirSync(outside, { recursive: true })
    writeFileSync(join(outside, 'secret.txt'), 'x')
    symlinkSync(outside, join(work, 'customizations', 'escape'))
    const io = fakeIo(() => 'hang')

    assert.equal(await answerPathAllowed(io, work, join(work, 'customizations', 'a'), here), true)
    assert.equal(await answerPathAllowed(io, work, work, here), true)
    assert.equal(await answerPathAllowed(io, work, join(work, 'customizations', 'new-one'), here), true, 'a folder about to be made')
    assert.equal(await answerPathAllowed(io, work, join(outside, 'secret.txt'), here), false)
    assert.equal(await answerPathAllowed(io, work, `${work}/customizations/../../outside`, here), false, '..')
    assert.equal(await answerPathAllowed(io, work, join(work, 'customizations', 'escape', 'secret.txt'), here), false, 'a link out of the work folder')
    assert.equal(await answerPathAllowed(io, work, `${work}-evil/x`, here), false, 'a sibling that starts the same')
    assert.equal(await answerPathAllowed(io, work, `${work}/missing/../../outside`, here), false, '.. after a missing part')
    assert.equal(await answerPathAllowed(io, work, '', here), false, 'an empty path is never the current folder')
    assert.equal(await realPath(io, ''), null)
    assert.equal(await realPath(io, join(tmp, 'nothing-here')), null)

    // Through the tool call: a path in an answer outside the work folder refuses the whole answer; a null sourcePath is "no path".
    const entry = (sourcePath: string | null) => ({ id: 'a', name: 'A', state: 'not applied', sourcePath, contributions: [], onInOtherIdes: [], lastJob: null, lastReport: null, changedSinceApply: false, note: null })
    const list = (body: unknown) => fakeIo(fakeIde(() => ({ status: 200, body })))
    // An empty path is "no path" as well (the compiler's unlocated error has file ""): skipped, never resolved to the current folder.
    const ioOk = list({ customizations: [entry(join(work, 'customizations', 'a')), entry(null), entry('')] })
    const text = await callTool(new Link(ioOk, runInfo(), 's1'), 'customization_list', {}, ioOk.time + 60_000, { root: work, os: here })
    assert.equal(JSON.parse(text).customizations.length, 3)
    const failed = { job: 'job-1', state: 'done', report: { outcome: 'COMPILE_FAILED', errors: [{ file: join(work, 'customizations', 'a', 'src', 'A.kt'), line: 1, column: 1, message: 'm' }, { file: '', line: 0, column: 0, message: 'the compiler exited with code 1' }] } }
    const ioFailed = list(failed)
    assert.equal(JSON.parse(await callTool(new Link(ioFailed, runInfo(), 's1'), 'customization_apply', { id: 'a' }, ioFailed.time + 60_000, { root: work, os: here })).report.outcome, 'COMPILE_FAILED')
    for (const bad of [
      { customizations: [entry(join(outside, 'secret.txt'))] },
      { customizations: [entry(null), entry(`${work}/customizations/../../outside`)] },
      { id: 'c', path: join(work, 'customizations', 'escape') },
      { job: 'job-1', state: 'done', report: { outcome: 'COMPILE_FAILED', errors: [{ file: '/etc/passwd', line: 1, message: 'm' }] } },
    ]) {
      const ioBad = list(bad)
      await assert.rejects(callTool(new Link(ioBad, runInfo(), 's1'), 'customization_list', {}, ioBad.time + 60_000, { root: work, os: here }), (e: unknown) => {
        assert.ok(e instanceof LinkError)
        assert.match(e.message, /outside the work folder/)
        return true
      })
    }
  })
})
