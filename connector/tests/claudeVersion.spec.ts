import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { claudeVersionOk } from '../../claude-plugin/hooks/lib/claudeVersion.ts'

describe('claudeVersion', () => {
  test('claude version floor 2.1.328', () => {
    assert.equal(claudeVersionOk('2.1.327'), false)
    assert.equal(claudeVersionOk('2.1.332'), true)
    assert.equal(claudeVersionOk('2.1.328'), true)
    assert.equal(claudeVersionOk('2.2.0'), true)
    assert.equal(claudeVersionOk('3.0.0'), true)
    assert.equal(claudeVersionOk('2.0.999'), false)
    assert.equal(claudeVersionOk('1.9.400'), false)
    assert.equal(claudeVersionOk('2.1.332 (Claude Code)'), true)
    assert.equal(claudeVersionOk('2.1.330-beta.1'), true)
    assert.equal(claudeVersionOk(''), false)
    assert.equal(claudeVersionOk('garbage'), false)
  })
})
