// A tool call over the link, following its job (spec §7.2 "Long work is a job"): waits of at most 25 s each, repeated while
// the job answers "running", until it is done or the caller's deadline. A cut-off wait never stops the job in the IDE.
import { Link, LinkError, NOT_REACHABLE } from './link.ts'
import { answerPathAllowed, type OsFamily } from './paths.ts'
import { linkOffText } from './texts.ts'

/** The longest wait one request asks the IDE for (the IDE caps it at 25 s too). */
export const WAIT_STEP_MS = 25_000

/** The shortest step: a wait answered "running" sooner than this is followed by a pause, so an IDE that answers at once is not polled in a tight loop. */
export const MIN_STEP_MS = 250

export const STILL_RUNNING = 'still running; call customization_list for the result'

/** The work folder an answer's file paths must be in (spec §7.2), and the OS that says how to compare them. */
export type WorkFolder = { root: string; os: OsFamily }

/**
 * The keys whose string values are file paths in the IDE's answers to the tools of tools.json: customization_create's `path`,
 * customization_list's `sourcePath`, a compile error's `file` (the Report's `errors[]`). The contract replay
 * (connector/tests/link.spec.ts) fails when a recorded answer in connector/contract carries a path under any other key.
 */
export const ANSWER_PATH_KEYS: ReadonlySet<string> = new Set(['path', 'sourcePath', 'file'])

const TOOL_NAME = /^[a-z0-9_]{1,64}$/
const JOB_ID = /^[A-Za-z0-9._~-]{1,200}$/

/** The id of the job a 200 answer says is still running, else null. A job id that is not plain is refused, never put into a path. */
function runningJob(reply: { status: number; json: unknown }): string | null {
  if (reply.status !== 200 || reply.json === null || typeof reply.json !== 'object') return null
  const a = reply.json as Record<string, unknown>
  if (a.state !== 'running') return null
  if (typeof a.job !== 'string' || !JOB_ID.test(a.job) || a.job === '.' || a.job === '..') throw new LinkError('refused: the IDE sent a job id that is not plain')
  return a.job
}

function pathsIn(v: unknown, out: string[]): string[] {
  if (Array.isArray(v)) for (const x of v) pathsIn(x, out)
  else if (v !== null && typeof v === 'object') {
    for (const [k, x] of Object.entries(v)) {
      // null and "" mean "no path": skipped, never resolved (an empty path would be the current folder).
      if (ANSWER_PATH_KEYS.has(k) && typeof x === 'string') {
        if (x !== '') out.push(x)
      } else pathsIn(x, out)
    }
  }
  return out
}

async function checkPaths(link: Link, json: unknown, work: WorkFolder): Promise<void> {
  for (const p of pathsIn(json, [])) {
    if (!(await answerPathAllowed(link.io, work.root, p, work.os))) throw new LinkError('refused: the IDE answer names a file outside the work folder')
  }
}

function textOf(link: Link, reply: { status: number; json: unknown }): string {
  const a = (reply.json ?? {}) as Record<string, unknown>
  if (reply.status === 200) return JSON.stringify(reply.json)
  if (reply.status === 403 && a.link === 'waiting for approval in the IDE') return linkOffText('waiting', link.ide)
  if (typeof a.error === 'string') return a.error
  if (typeof a.link === 'string') return `Monet: ${a.link}`
  return `Monet: the IDE answered with status ${reply.status}`
}

/**
 * Calls the tool `name` with `input` and returns the text for Claude: the IDE's answer (JSON), its error text, or, when its
 * job is still running at `deadlineMs` (epoch milliseconds, `io.now()`'s clock), STILL_RUNNING. An answer naming a file whose
 * real location is outside `work` is refused (LinkError, spec §7.2). A LinkError from the link (an answer that is not signed,
 * or none) ends the call at once; nothing is retried. When that happens to a wait, the error says the job may still be running
 * in the IDE and where its result shows up.
 */
export async function callTool(link: Link, name: string, input: unknown, deadlineMs: number, work: WorkFolder): Promise<string> {
  if (!TOOL_NAME.test(name)) throw new LinkError('refused: not a tool name')
  let reply = await link.call(`/v1/tools/${name}`, input ?? {})
  await checkPaths(link, reply.json, work)
  let job = runningJob(reply)
  while (job !== null) {
    const left = deadlineMs - (await link.io.now())
    if (left <= 0) return `${STILL_RUNNING} (job ${job})`
    const stepStart = await link.io.now()
    try {
      reply = await link.call(`/v1/jobs/${job}/wait`, { maxMs: Math.max(MIN_STEP_MS, Math.min(WAIT_STEP_MS, Math.ceil(left))) })
    } catch (e) {
      if (e instanceof LinkError && e.kind === 'not-reachable') {
        throw new LinkError(`${NOT_REACHABLE}; job ${job} may still be running in the IDE; call customization_list for its result`, 'not-reachable')
      }
      throw e
    }
    await checkPaths(link, reply.json, work)
    const next = runningJob(reply)
    if (next !== null && next !== job) throw new LinkError('refused: the IDE answered for another job')
    job = next
    if (job !== null) {
      const took = (await link.io.now()) - stepStart
      if (took < MIN_STEP_MS) await link.io.sleep(MIN_STEP_MS - took)
    }
  }
  return textOf(link, reply)
}
