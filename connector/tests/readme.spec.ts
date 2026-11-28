import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// claude-plugin/README.md lists the mods API calls the connector makes and the hosts it declares (spec §8.5); the checked-in
// output of `claude plugin validate claude-plugin` (connector/validate-snapshot.txt) is what Claude Code itself reads from the
// mod. The two lists must be equal.
const REPO = fileURLToPath(new URL('../../', import.meta.url)).replace(/\/+$/, '')
const SNAPSHOT = new URL('../validate-snapshot.txt', import.meta.url)
const README = new URL('../../claude-plugin/README.md', import.meta.url)

/** Absolute paths of this checkout as `<repo>`, so the snapshot is the same on every machine. */
function normalized(text: string): string {
  return text.split(REPO).join('<repo>')
}

/** The bullets (`- \`…\``) of the README section with this heading. */
function bullets(readme: string, heading: string): string[] {
  const start = readme.indexOf(`\n## ${heading}\n`)
  assert.ok(start >= 0, `README has a "## ${heading}" section`)
  const rest = readme.slice(start + heading.length + 5)
  const section = rest.slice(0, rest.search(/\n## |$/))
  return [...section.matchAll(/^- `([^`]+)`\s*$/gm)].map((m) => m[1] ?? '').sort()
}

describe('readme', () => {
  test('README lists the calls and hosts of the validate snapshot', () => {
    const raw = readFileSync(SNAPSHOT, 'utf8')
    const snapshot = normalized(raw)
    assert.equal(raw, snapshot, 'the snapshot carries no absolute path of a checkout')
    assert.ok(!/\/Users\/|\/home\/|[A-Za-z]:\\Users\\/.test(snapshot), 'the snapshot names no home folder')
    assert.match(snapshot, /Validation passed/, 'the snapshot is of a passing validate')

    // A list too long for one line runs on to further lines, each with its label.
    const callsLines = [...snapshot.matchAll(/❯ \.\/register\.tsx calls: (.*)$/gm)].map((m) => m[1] ?? '')
    assert.ok(callsLines.length > 0, 'the snapshot has a "calls:" line')
    const calls = callsLines.join(', ').split(', ').map((c) => c.replace(/ \(via [^)]*\)$/, '').trim()).sort()
    assert.ok(calls.length > 0 && calls.every((c) => /^\$\.[a-z]+\.[A-Za-z]+$/.test(c)), `calls read from the snapshot: ${calls}`)
    const hostsLine = /^Hosts: (.*)$/m.exec(snapshot)?.[1] ?? assert.fail('the snapshot has no "Hosts:" line')
    const hosts = hostsLine.split(', ').map((h) => h.replace(/ \([^)]*\)$/, '').trim()).sort()

    const readme = readFileSync(README, 'utf8')
    assert.deepEqual(bullets(readme, 'Mods API calls'), calls, 'README "Mods API calls" = the snapshot\'s calls')
    assert.deepEqual(bullets(readme, 'Hosts'), hosts, 'README "Hosts" = the snapshot\'s hosts')
    assert.deepEqual(hosts, ['127.0.0.1'])
  })
})
