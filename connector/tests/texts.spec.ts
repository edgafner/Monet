import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { linkOffText } from '../../claude-plugin/hooks/lib/texts.ts'

describe('texts', () => {
  test('link-off texts are distinct', () => {
    assert.notEqual(linkOffText('not-installed'), linkOffText('link-off'))
    const all = (['no-ide', 'not-installed', 'link-off', 'waiting'] as const).map((s) => linkOffText(s, 'IntelliJ IDEA 2026.3.1'))
    assert.equal(new Set(all).size, 4)
    // The spec's wording (§7.3, §8.3).
    assert.match(linkOffText('link-off'), /the IDE plugin is installed; switch the link on in the IDE, or restart it to finish the install/i)
    assert.match(linkOffText('waiting', 'IntelliJ IDEA'), /Waiting for you to allow the link in IntelliJ IDEA/)
    assert.match(linkOffText('not-installed', 'IntelliJ IDEA 2026.3.1'), /IntelliJ IDEA 2026\.3\.1 is running without the IDE plugin/)
    assert.match(linkOffText('not-installed', 'IntelliJ IDEA 2026.3.1'), /Install and connect/)
  })
})
