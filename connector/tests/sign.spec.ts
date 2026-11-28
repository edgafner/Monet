import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { createHash, createHmac, randomBytes } from 'node:crypto'
import { hexToBytes, hmacSha256Hex, requestMac, responseMac, sha256Hex } from '../../claude-plugin/hooks/lib/sign.ts'
import { CONTRACT_DIR, fakeIo, readJson } from './fake-io.ts'

const io = fakeIo(() => 'hang')

describe('sign', () => {
  test('signatures match the contract vectors', async () => {
    const v = readJson(new URL('signing.json', CONTRACT_DIR))
    const token = hexToBytes(v.token)
    assert.equal(token.length, 32)
    assert.equal(await requestMac(io, token, v.method, v.path, v.nonce, v.time, v.body), v.requestMac)
    assert.equal(await responseMac(io, token, v.nonce, v.status, v.responseBody), v.responseMac)
    // One changed input changes the MAC.
    assert.notEqual(await requestMac(io, token, v.method, v.path, v.nonce, v.time + 1, v.body), v.requestMac)
    assert.notEqual(await responseMac(io, token, v.nonce, v.status + 1, v.responseBody), v.responseMac)
    assert.throws(() => hexToBytes('abc'))
    assert.throws(() => hexToBytes('zz'))
  })

  test('hmac-sha256 on sha256 matches openssl', async () => {
    const key = hexToBytes('000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f')
    assert.equal(
      await hmacSha256Hex(io, key, 'monet-req-v1\nPOST\n/tool/echo\nn0nce\n1700000000\nabc'),
      '4a75039a41dda5e3a38b617c7d5f5d29966a9f6a26f175256eed013c1fd35cc9',
    )
    assert.equal(await sha256Hex(io, 'abc'), 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad')
    // Against node's HMAC: empty message, non-ASCII text, a key of exactly one block and keys longer than one block (hashed first).
    for (const [keyLen, msg] of [[32, ''], [32, 'grüße ✓'], [64, 'x'], [65, 'y'], [200, 'z'.repeat(1000)]] as const) {
      const k = new Uint8Array(randomBytes(keyLen))
      const expected = createHmac('sha256', k).update(msg, 'utf8').digest('hex')
      assert.equal(await hmacSha256Hex(io, k, msg), expected, `key ${keyLen} bytes`)
    }
    assert.equal(await sha256Hex(io, 'grüße'), createHash('sha256').update('grüße', 'utf8').digest('hex'))
  })
})
