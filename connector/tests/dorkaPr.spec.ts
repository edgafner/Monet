import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import {
  lineFor, upsertLine, nextDorkaVersion, setGradleVersion, setConfVersion, addChangelogLine, descriptionFromPluginXml, setDescription,
} from '../../.github/scripts/dorka-pr/edit.ts'
// One `describe` per spec file: node's JUnit reporter writes a <testsuite tests="N"> only for a suite, and the build's check reads that count.

const zip = (v: string) => `https://github.com/edgafner/Monet/releases/download/${v}/Monet-${v}.zip`
const ln = (branch: string, version: string) => ({ branch, version, sinceBuild: branch, untilBuild: `${branch}.*`, zipUrl: zip(version) })
const monet = (lines: object[]) =>
  JSON.stringify({ pluginId: 'com.gafner.monet', name: 'Monet', description: 'AI in the IDE', lines }, null, 2) + '\n'
const branches = (text: string) => JSON.parse(text).lines.map((l: { branch: string }) => l.branch)

// dorka's CHANGELOG head as on origin/main
const CHANGELOG = `# Changelog

Dorkag is a documentation server built with Ktor

## [[Unreleased]]

### Added

### Changed

### Deprecated

### Removed

### Fixed

### Security

## [[2026.11.27]] - 2026-11-27

### Changed

- Bundled documentation: the privacy policy no longer names a specific model
`

describe('dorka-pr', () => {
  test('replaces its own branch', () => {
    const r = upsertLine(monet([ln('262', '2026.2.9'), ln('263', '2026.3.2')]), lineFor('2026.3.3', '263', '263.*'))
    assert.equal(r.changed, true); assert.equal(r.dropped, null)
    const lines = JSON.parse(r.text).lines
    assert.deepEqual(lines[0], ln('262', '2026.2.9')); assert.equal(lines[1].version, '2026.3.3'); assert.equal(lines.length, 2)
  })
  test('adds a new branch, sorted', () => {
    const r = upsertLine(monet([ln('263', '2026.3.2'), ln('262', '2026.2.9')]), lineFor('2027.1.0', '271', '271.*'))
    assert.deepEqual(branches(r.text), ['262', '263', '271']); assert.equal(r.dropped, null)
  })
  test('a fourth line drops the lowest', () => {
    const r = upsertLine(monet([ln('261', '2026.1.0'), ln('262', '2026.2.9'), ln('263', '2026.3.2')]), lineFor('2027.1.0', '271', '271.*'))
    assert.deepEqual(branches(r.text), ['262', '263', '271']); assert.equal(r.dropped, '261'); assert.equal(r.changed, true)
  })
  test('an incoming line older than three newer ones is not added', () => {
    const input = monet([ln('263', '2026.3.2'), ln('271', '2027.1.0'), ln('272', '2027.2.0')])
    const r = upsertLine(input, lineFor('2026.2.10', '262', '262.*'))
    assert.equal(r.changed, false); assert.equal(r.dropped, '262'); assert.equal(r.text, input)
  })
  test('sameVersionIsUnchanged', () => {
    const input = monet([ln('262', '2026.2.9'), ln('263', '2026.3.2')])
    const r = upsertLine(input, lineFor('2026.3.2', '263', '263.*'))
    assert.equal(r.changed, false); assert.equal(r.text, input); assert.equal(r.dropped, null)
  })
  test('adds to an empty list', () => {
    const r = upsertLine(monet([]), lineFor('2026.3.2', '263', '263.*'))
    assert.deepEqual(JSON.parse(r.text).lines, [ln('263', '2026.3.2')])
  })
  test('keeps the other fields', () => {
    const r = upsertLine(monet([ln('262', '2026.2.9')]), lineFor('2026.3.2', '263', '263.*'))
    const data = JSON.parse(r.text)
    assert.equal(data.pluginId, 'com.gafner.monet'); assert.equal(data.name, 'Monet'); assert.equal(data.description, 'AI in the IDE')
    assert.ok(r.text.endsWith('}\n')); assert.ok(!r.text.endsWith('\n\n'))
  })
  test('lineFor builds the zip url', () => {
    assert.deepEqual(lineFor('2026.3.3', '263', '263.*'), {
      branch: '263', version: '2026.3.3', sinceBuild: '263', untilBuild: '263.*',
      zipUrl: 'https://github.com/edgafner/Monet/releases/download/2026.3.3/Monet-2026.3.3.zip',
    })
  })
  test('lineFor takes the first component', () => assert.equal(lineFor('x', '263.7307', '263.*').branch, '263'))

  test('today when free', () => assert.equal(nextDorkaVersion('2026.11.27', '2026.12.02', ['2026.11.27']), '2026.12.02'))
  test('todayAlreadyReleased', () =>
    assert.equal(nextDorkaVersion('2026.12.02', '2026.12.02', ['2026.11.27', '2026.12.02']), '2026.12.03'))
  test('unreleased newer version is kept', () => assert.equal(nextDorkaVersion('2026.12.01', '2026.12.02', ['2026.11.27']), '2026.12.01'))
  test('monthRollover', () => assert.equal(nextDorkaVersion('2026.11.30', '2026.11.30', ['2026.11.30']), '2026.12.01'))
  test('yearRollover', () => assert.equal(nextDorkaVersion('2026.12.31', '2026.12.31', ['2026.12.31']), '2027.01.01'))

  test('adds the line under Changed', () => {
    const out = addChangelogLine(CHANGELOG, '- Monet 2026.3.3 for IDE 263')
    assert.ok(out.includes('### Changed\n\n- Monet 2026.3.3 for IDE 263\n\n### Deprecated'))
    assert.ok(out.includes('## [[2026.11.27]] - 2026-11-27\n\n### Changed\n\n- Bundled documentation'))
  })
  test('appends after existing items, once', () => {
    const withItem = CHANGELOG.replace('### Changed\n\n### Deprecated', '### Changed\n\n- Bump dependencies\n\n### Deprecated')
    const once = addChangelogLine(withItem, '- Monet 2026.3.3 for IDE 263')
    assert.ok(once.includes('### Changed\n\n- Bump dependencies\n- Monet 2026.3.3 for IDE 263\n\n### Deprecated'))
    assert.equal(addChangelogLine(once, '- Monet 2026.3.3 for IDE 263'), once)
  })
  test('missingSectionThrows', () => {
    assert.throws(() => addChangelogLine(CHANGELOG.replace('### Changed\n\n### Deprecated', '### Deprecated'), '- x'), /Changed/)
    assert.throws(() => addChangelogLine(CHANGELOG.replace('## [[Unreleased]]', '## [[Next]]'), '- x'), /Unreleased/)
  })
  test('sets both version lines', () => {
    assert.equal(setGradleVersion('a=1\ndorkaVersion=2026.11.27\nb=2\n', '2026.12.02'), 'a=1\ndorkaVersion=2026.12.02\nb=2\n')
    assert.equal(setConfVersion('app {\n    dorkaVersion = "2026.11.27"\n}\n', '2026.12.02'), 'app {\n    dorkaVersion = "2026.12.02"\n}\n')
  })
  test('missingVersionLineThrows', () => {
    assert.throws(() => setGradleVersion('a=1\n', '2026.12.02'), /dorkaVersion/)
    assert.throws(() => setConfVersion('app {}\n', '2026.12.02'), /dorkaVersion/)
  })
  test('description from CDATA', () => {
    const xml = '<idea-plugin><name>Monet</name><description><![CDATA[<p>Hi &amp; <b>x</b></p>]]></description></idea-plugin>'
    assert.equal(descriptionFromPluginXml(xml), '<p>Hi &amp; <b>x</b></p>')
  })
  test('description from escaped text', () => {
    assert.equal(descriptionFromPluginXml('<idea-plugin><description>&lt;p&gt;A &amp; B&lt;/p&gt;</description></idea-plugin>'), '<p>A & B</p>')
    assert.throws(() => descriptionFromPluginXml('<idea-plugin></idea-plugin>'), /description/)
  })
  test('setDescription changes the field', () => {
    const r = setDescription(monet([ln('263', '2026.3.2')]), '<p>New</p>')
    assert.equal(r.changed, true); assert.ok(r.text.endsWith('\n'))
    const data = JSON.parse(r.text)
    assert.equal(data.description, '<p>New</p>'); assert.equal(data.name, 'Monet'); assert.deepEqual(data.lines, [ln('263', '2026.3.2')])
  })
  test('setDescription is unchanged when equal', () => {
    const input = monet([ln('263', '2026.3.2')])
    const r = setDescription(input, 'AI in the IDE')
    assert.equal(r.changed, false); assert.equal(r.text, input)
  })
})
