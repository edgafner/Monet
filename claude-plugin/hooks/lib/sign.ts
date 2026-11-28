// Request and response signatures of the link (spec §7.2), the same strings as the IDE's Signing.kt. HMAC-SHA256 is built
// here per RFC 2104 on `io.sha256`, because `crypto.subtle` in mods has only `digest` (findings §18.17). Nothing here logs.
import type { Io } from './io.ts'

const BLOCK = 64
const UTF8 = new TextEncoder()

export function bytesToHex(bytes: Uint8Array): string {
  let out = ''
  for (const b of bytes) out += b.toString(16).padStart(2, '0')
  return out
}

/** Decodes lowercase or uppercase hex; throws on an odd length or a non-hex digit. */
export function hexToBytes(hex: string): Uint8Array {
  if (hex.length % 2 !== 0 || !/^[0-9a-fA-F]*$/.test(hex)) throw new Error('not a hex string')
  const out = new Uint8Array(hex.length / 2)
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16)
  return out
}

function concat(a: Uint8Array, b: Uint8Array): Uint8Array {
  const out = new Uint8Array(a.length + b.length)
  out.set(a, 0)
  out.set(b, a.length)
  return out
}

export async function sha256Hex(io: Io, data: string): Promise<string> {
  return bytesToHex(await io.sha256(UTF8.encode(data)))
}

/** Lowercase-hex HMAC-SHA256 of `data` (UTF-8) under `key`: a key longer than one block is hashed first, then padded with zeros. */
export async function hmacSha256Hex(io: Io, key: Uint8Array, data: string): Promise<string> {
  const k = new Uint8Array(BLOCK)
  k.set(key.length > BLOCK ? await io.sha256(key) : key)
  const inner = new Uint8Array(BLOCK)
  const outer = new Uint8Array(BLOCK)
  for (let i = 0; i < BLOCK; i++) {
    inner[i] = (k[i] ?? 0) ^ 0x36
    outer[i] = (k[i] ?? 0) ^ 0x5c
  }
  const innerHash = await io.sha256(concat(inner, UTF8.encode(data)))
  return bytesToHex(await io.sha256(concat(outer, innerHash)))
}

/** `token` is the run file's 32 bytes (hex-decoded); `time` epoch milliseconds. */
export async function requestMac(io: Io, token: Uint8Array, method: string, path: string, nonce: string, time: number, body: string): Promise<string> {
  return hmacSha256Hex(io, token, `monet-req-v1\n${method}\n${path}\n${nonce}\n${time}\n${await sha256Hex(io, body)}`)
}

export async function responseMac(io: Io, token: Uint8Array, nonce: string, status: number, body: string): Promise<string> {
  return hmacSha256Hex(io, token, `monet-resp-v1\n${nonce}\n${status}\n${await sha256Hex(io, body)}`)
}

/** Compares two strings in time that depends only on their lengths (a signature has a fixed length). */
export function equalsConstantTime(a: string, b: string): boolean {
  if (a.length !== b.length) return false
  let diff = 0
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i)
  return diff === 0
}
