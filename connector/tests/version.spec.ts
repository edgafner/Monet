import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { versionFits } from '../../claude-plugin/hooks/lib/version.ts'
// One `describe` per spec file: node's JUnit reporter writes a <testsuite tests="N"> only for a suite, and the build's check reads that count.
describe('version', () => {
  test('equal protocol fits', () => assert.equal(versionFits({ protocol: 1 }, { protocol: 1 }), true))
  test('different protocol does not fit', () => assert.equal(versionFits({ protocol: 1 }, { protocol: 2 }), false))
})
