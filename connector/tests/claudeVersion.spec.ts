import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { claudeVersionAtLeast, claudeVersionOk, TOOL_RUN_SINCE } from '../../claude-plugin/hooks/lib/claudeVersion.ts'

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
    // tool.run exists from 2.1.326: below it the mod registers no tools.
    assert.equal(claudeVersionAtLeast('2.1.325', TOOL_RUN_SINCE), false)
    assert.equal(claudeVersionAtLeast('2.1.326', TOOL_RUN_SINCE), true)
    assert.equal(claudeVersionAtLeast('2.1.327', TOOL_RUN_SINCE), true)
    assert.equal(claudeVersionAtLeast('', TOOL_RUN_SINCE), false)
  })
})
