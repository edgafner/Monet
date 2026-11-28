// The oldest Claude Code the connector works with (spec §7.3): `tool.run` from 2.1.326, the manifest's `network` field from 2.1.328.
export const MIN_CLAUDE_VERSION: readonly [number, number, number] = [2, 1, 328]

/** The first Claude Code with the `tool.run` event: below it the tools could never be answered, so they are not registered. */
export const TOOL_RUN_SINCE: readonly [number, number, number] = [2, 1, 326]

/** Whether `v` (as `$.session.version()` gives it, maybe with a suffix such as "-beta.1" or " (Claude Code)") is `min` or newer. */
export function claudeVersionAtLeast(v: string, min: readonly [number, number, number]): boolean {
  const m = /^\s*(\d+)\.(\d+)\.(\d+)/.exec(v)
  if (!m) return false
  const got = [Number(m[1]), Number(m[2]), Number(m[3])]
  for (const [i, want] of min.entries()) {
    const have = got[i] ?? 0
    if (have !== want) return have > want
  }
  return true
}

/** Whether `v` is 2.1.328 or newer. */
export function claudeVersionOk(v: string): boolean {
  return claudeVersionAtLeast(v, MIN_CLAUDE_VERSION)
}
