import { describe, test, after } from 'node:test'; import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { candidatePrivateRoots, guardTarget, guardedPaths, inAnyPrivateRoot, osForUnknown } from '../../claude-plugin/hooks/lib/guard.ts'
import { isInPrivateFolder, type OsFamily } from '../../claude-plugin/hooks/lib/paths.ts'
import { FakeIo, fakeIo } from './fake-io.ts'
import type { IoStat } from '../../claude-plugin/hooks/lib/io.ts'

// A real temp folder (on macOS under /var, itself a link to /private/var) with a real symbolic link.
const tmp = mkdtempSync(join(tmpdir(), 'monet-guard-'))
after(() => rmSync(tmp, { recursive: true, force: true }))
// As `$.fs.stat` (findings §18.7): a case alias keeps its own spelling in realPath (node's realpath gives the on-disk case).
class AliasKeepingIo extends FakeIo {
  override async stat(p: string, opts: { resolve: true }): Promise<IoStat> {
    const s = await super.stat(p, opts)
    if (s.realPath === undefined || !s.realPath.toLowerCase().endsWith(p.toLowerCase())) return s
    return { ...s, realPath: s.realPath.slice(0, s.realPath.length - p.length) + p }
  }
}

const here: OsFamily = process.platform === 'darwin' ? 'mac' : process.platform === 'win32' ? 'windows' : 'linux'

describe('guard', () => {
  test('private-folder guard: direct, .., symlink, case alias, new file, each path field', async () => {
    const priv = join(tmp, 'Monet')
    const outside = join(tmp, 'project')
    mkdirSync(join(priv, 'run'), { recursive: true })
    mkdirSync(outside, { recursive: true })
    writeFileSync(join(priv, 'run', 'ide-1.json'), '{}')
    writeFileSync(join(outside, 'a.kt'), '')
    symlinkSync(priv, join(outside, 'link-to-private'))
    symlinkSync(join(priv, 'run', 'made-through-link.json'), join(outside, 'dangling'))
    const io = fakeIo(() => 'hang')
    const inPriv = (p: string, os: OsFamily = here) => isInPrivateFolder(io, priv, p, os)

    assert.equal(await inPriv(join(priv, 'run', 'ide-1.json')), true, 'direct')
    assert.equal(await inPriv(priv), true, 'the folder itself')
    assert.equal(await inPriv(`${outside}/../Monet/run/ide-1.json`), true, '..')
    assert.equal(await inPriv(`${priv}/../project/a.kt`), false, '.. out of it')
    assert.equal(await inPriv(join(outside, 'link-to-private', 'run', 'ide-1.json')), true, 'symlink')
    assert.equal(await inPriv(join(outside, 'link-to-private')), true, 'the link itself')
    assert.equal(await inPriv(join(tmp, 'MONET', 'run', 'IDE-1.json'), 'mac'), true, 'case alias on a case-insensitive system')
    const alias = new AliasKeepingIo(() => 'hang')
    for (const os of ['mac', 'windows'] as const) {
      assert.equal(await isInPrivateFolder(alias, priv, join(tmp, 'MONET', 'run', 'IDE-1.json'), os), true, `case alias kept in realPath (${os})`)
      assert.equal(await isInPrivateFolder(alias, priv, join(tmp, 'monet', 'new.json'), os), true, `case alias, new file (${os})`)
    }
    assert.equal(await inPriv(join(priv, 'run', 'new.json')), true, 'new file')
    assert.equal(await inPriv(join(priv, 'new-folder', 'deeper', 'new.json')), true, 'new file in new folders')
    assert.equal(await inPriv(join(outside, 'link-to-private', 'new.json')), true, 'new file through a link')
    assert.equal(await inPriv(join(outside, 'dangling')), true, 'a link that leads nowhere cannot be judged: refused')
    assert.equal(await inPriv(`${outside}/missing/../../Monet/x`), true, '.. after a missing part cannot be judged: refused')
    assert.equal(await inPriv(join(outside, 'a.kt')), false)
    assert.equal(await inPriv(join(outside, 'new.kt')), false, 'new file outside')
    assert.equal(await inPriv(`${priv}-other/x`), false, 'a sibling that starts the same')

    // The path fields of Read/Write/Edit (file_path), NotebookEdit (notebook_path), Grep/Glob (path).
    assert.deepEqual(guardedPaths({ file_path: '/a', content: '/b' }), ['/a'])
    assert.deepEqual(guardedPaths({ notebook_path: '/n.ipynb', new_source: 'x' }), ['/n.ipynb'])
    assert.deepEqual(guardedPaths({ pattern: '*.kt', path: '/g' }), ['/g'])
    assert.deepEqual(guardedPaths({ file_path: '/a', path: '/b', notebook_path: '/c' }).sort(), ['/a', '/b', '/c'])
    assert.deepEqual(guardedPaths({ path: 3, file_path: null, pattern: 'x' }), [])
    for (const input of [
      { file_path: join(priv, 'run', 'ide-1.json') },
      { notebook_path: join(outside, 'link-to-private', 'n.ipynb') },
      { path: join(outside, 'link-to-private') },
    ]) {
      const hits = await Promise.all(guardedPaths(input).map((p) => inPriv(p)))
      assert.deepEqual(hits, [true], JSON.stringify(input))
    }
    assert.deepEqual(await Promise.all(guardedPaths({ path: outside, file_path: join(outside, 'a.kt') }).map((p) => inPriv(p))), [false, false])

    // The path the mod judges for a raw value: `~` under home, a relative path under the session folder, absolute as given.
    assert.equal(guardTarget('~', '/h', '/p', 'mac'), '/h')
    assert.equal(guardTarget('~/Library/x', '/h', '/p', 'mac'), '/h/Library/x')
    assert.equal(guardTarget('~/x', '/h/', '/p', 'linux'), '/h/x')
    assert.equal(guardTarget('~\\x', 'C:\\Users\\u', 'C:\\p', 'windows'), 'C:\\Users\\u\\x')
    assert.equal(guardTarget('~\\x', '/h', '/p', 'linux'), '/p/~\\x', 'a backslash is a name character off windows')
    assert.equal(guardTarget('~other/x', '/h', '/p', 'mac'), '/p/~other/x')
    assert.equal(guardTarget('src/a.kt', '/h', '/p', 'mac'), '/p/src/a.kt')
    assert.equal(guardTarget('../../h/x', '/h', '/p/q', 'linux'), '/p/q/../../h/x')
    assert.equal(guardTarget('/abs/x', '/h', '/p', 'mac'), '/abs/x')
    assert.equal(guardTarget('C:/x', 'C:\\h', 'C:\\p', 'windows'), 'C:/x')
    assert.equal(guardTarget('\\\\srv\\s', 'C:\\h', 'C:\\p', 'windows'), '\\\\srv\\s')
    assert.equal(guardTarget('', '/h', '/p', 'mac'), '')
    // Joined with a relative part, `..` is folded by the real-location check like any other path.
    assert.equal(await inPriv(guardTarget(`../Monet/run/ide-1.json`, '/nowhere', outside, here)), true, 'relative .. into the private folder')

    // The fallback where the OS or home folder cannot be told: every private folder that can be derived, never all paths.
    assert.deepEqual(candidatePrivateRoots({ os: 'mac', home: '/h', env: {} }), ['/h/Library/Application Support/Monet'])
    assert.deepEqual(candidatePrivateRoots({ home: '/h', env: { XDG_DATA_HOME: '/x' } }), ['/h/Library/Application Support/Monet', '/x/monet', '/h\\AppData\\Roaming\\Monet'])
    assert.deepEqual(candidatePrivateRoots({ env: { APPDATA: 'C:\\A', XDG_DATA_HOME: '/x' } }), ['/x/monet', 'C:\\A\\Monet'])
    assert.deepEqual(candidatePrivateRoots({ env: {} }), [])
    assert.equal(osForUnknown('C:\\Users\\u\\a'), 'windows')
    assert.equal(osForUnknown('/home/u/a'), 'mac')
    const anyPriv = (p: string, roots: string[], also: string[] = []) => inAnyPrivateRoot(io, roots, p, also, osForUnknown(p))
    assert.equal(await anyPriv(join(priv, 'run', 'ide-1.json'), [priv]), true, 'fallback: inside a candidate root')
    assert.equal(await anyPriv(join(outside, 'link-to-private', 'run', 'ide-1.json'), [priv]), true, 'fallback: through a link')
    assert.equal(await anyPriv(join(outside, 'a.kt'), [priv]), false, 'fallback: an unrelated file goes through')
    assert.equal(await anyPriv(join(outside, 'dangling'), [priv]), false, 'fallback: an unjudgeable path outside every root goes through')
    assert.equal(await anyPriv('/u/other/Library/Application Support/Monet/run/ide-1.json', []), true, 'fallback: the mac shape')
    assert.equal(await anyPriv('/u/.local/share/MONET/run/x', []), true, 'fallback: the linux shape, any case')
    assert.equal(await anyPriv('C:\\Users\\u\\AppData\\Roaming\\Monet\\run\\x', []), true, 'fallback: the windows shape')
    assert.equal(await anyPriv('/x', [], ['~/Library/Application Support/Monet/run/x']), true, 'fallback: the raw spelling counts')
    assert.equal(await anyPriv('/u/Library/Application Support/Monetary/x', []), false, 'fallback: a name that only starts the same')
  })
})
