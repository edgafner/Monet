import { describe, test } from 'node:test'; import assert from 'node:assert/strict'
import { Link } from '../../claude-plugin/hooks/lib/link.ts'
import { callTool, MIN_STEP_MS, STILL_RUNNING, WAIT_STEP_MS } from '../../claude-plugin/hooks/lib/wait.ts'
import { LinkError } from '../../claude-plugin/hooks/lib/link.ts'
import { CONTRACT_DIR, fakeIde, fakeIo, readJson, runInfo, WORK_FOLDER } from './fake-io.ts'

const run = runInfo()
const JOB = 'job-0f3c2a1e-0000-4000-8000-00000000abcd'

function withJob(v: unknown): unknown {
  return JSON.parse(JSON.stringify(v).split('<job>').join(JOB).split('<work>').join('/fake-home/.monet'))
}

describe('wait', () => {
  test('tool call follows the job until done', async () => {
    // contract/apply-cutoff-then-list.json: the apply answers running, a wait is cut off (running), the next wait is done.
    const doc = readJson(new URL('apply-cutoff-then-list.json', CONTRACT_DIR))
    const [apply, cutOff, done] = doc.exchanges
    let waits = 0
    const ide = fakeIde((seen, io) => {
      if (seen.path === apply.request.path) {
        assert.deepEqual(seen.body, apply.request.body)
        return { status: 200, body: withJob(apply.answer.body) }
      }
      assert.equal(seen.path, `/v1/jobs/${JOB}/wait`)
      const maxMs = (seen.body as { maxMs: number }).maxMs
      assert.ok(Number.isInteger(maxMs) && maxMs > 0 && maxMs <= WAIT_STEP_MS, `maxMs ${maxMs}`)
      waits++
      io.time += maxMs
      return waits < 3 ? { status: 200, body: withJob(cutOff.answer.body) } : { status: 200, body: withJob(done.answer.body) }
    })
    const io = fakeIo(ide)
    const text = await callTool(new Link(io, run, 's1'), 'customization_apply', apply.request.body, io.time + 300_000, WORK_FOLDER)
    assert.equal(waits, 3)
    assert.equal(io.fetchCalls, 4)
    assert.equal(WAIT_STEP_MS, 25_000)
    const answer = JSON.parse(text)
    assert.equal(answer.state, 'done')
    assert.equal(answer.report.outcome, 'LOADED')
    assert.deepEqual(answer, withJob(done.answer.body))

    // A first answer already done (an attach) is returned without a wait.
    const attach = readJson(new URL('apply-attaches.json', CONTRACT_DIR)).exchanges[0]
    const io2 = fakeIo(fakeIde(() => ({ status: 200, body: withJob(attach.answer.body) })))
    assert.equal(JSON.parse(await callTool(new Link(io2, run, 's1'), 'customization_apply', attach.request.body, io2.time + 60_000, WORK_FOLDER)).report.outcome, 'INVALID')
    assert.equal(io2.fetchCalls, 1)

    // Signed error answers become their text; a 403 while the link waits says so.
    const exists = readJson(new URL('create-exists.json', CONTRACT_DIR)).exchanges[0]
    const io3 = fakeIo(fakeIde(() => ({ status: exists.answer.status, body: exists.answer.body })))
    assert.match(await callTool(new Link(io3, run, 's1'), 'customization_create', exists.request.body, io3.time + 60_000, WORK_FOLDER), /exists already; call customization_list/)
    const io4 = fakeIo(fakeIde(() => ({ status: 403, body: { link: 'waiting for approval in the IDE' } })))
    assert.match(await callTool(new Link(io4, run, 's1'), 'customization_list', {}, io4.time + 60_000, WORK_FOLDER), /Waiting for you to allow the link in IntelliJ IDEA/)
    const unknown = readJson(new URL('unknown-job.json', CONTRACT_DIR)).exchanges[0]
    let first = true
    const io5 = fakeIo(fakeIde(() => {
      if (first) { first = false; return { status: 200, body: { job: 'job-gone', state: 'running' } } }
      return { status: 404, body: unknown.answer.body }
    }))
    assert.match(await callTool(new Link(io5, run, 's1'), 'customization_apply', { id: 'x' }, io5.time + 60_000, WORK_FOLDER), /unknown job/)
  })

  test('stops at the deadline with the list hint', async () => {
    const maxes: number[] = []
    const ide = fakeIde((seen, io) => {
      if (seen.path.startsWith('/v1/tools/')) return { status: 200, body: { job: JOB, state: 'running' } }
      const maxMs = (seen.body as { maxMs: number }).maxMs
      maxes.push(maxMs)
      io.time += maxMs
      return { status: 200, body: { job: JOB, state: 'running' } }
    })
    const io = fakeIo(ide)
    const start = io.time
    const text = await callTool(new Link(io, run, 's1'), 'customization_apply', { id: 'slow' }, start + 60_000, WORK_FOLDER)
    assert.match(text, /still running; call customization_list for the result/)
    assert.equal(text.startsWith(STILL_RUNNING), true)
    // 25 s, 25 s, then the 10 s left: never past the deadline, never more than 25 s at a time.
    assert.deepEqual(maxes, [25_000, 25_000, 10_000])
    assert.equal(io.time, start + 60_000)
    assert.equal(io.fetchCalls, 4)

    // A deadline already passed: the tool's own answer, then the hint, no wait.
    const late = fakeIo(fakeIde(() => ({ status: 200, body: { job: JOB, state: 'running' } })))
    assert.match(await callTool(new Link(late, run, 's1'), 'customization_remove', { id: 'x' }, late.time, WORK_FOLDER), /still running/)
    assert.equal(late.fetchCalls, 1)

    // An IDE that answers "running" at once is not polled in a tight loop: each step takes at least MIN_STEP_MS.
    const eager: number[] = []
    const quick = fakeIo(fakeIde((seen) => {
      if (seen.path.startsWith('/v1/jobs/')) eager.push((seen.body as { maxMs: number }).maxMs)
      return { status: 200, body: { job: JOB, state: 'running' } }
    }))
    assert.match(await callTool(new Link(quick, run, 's1'), 'customization_apply', { id: 'x' }, quick.time + 1_000, WORK_FOLDER), /still running/)
    assert.equal(MIN_STEP_MS, 250)
    assert.equal(eager.length, 4, `waits ${eager}`)
    assert.ok(eager.every((ms) => ms >= MIN_STEP_MS), `maxMs ${eager}`)

    // A wait that gets no trusted answer ends the call at once (no retry) and says where the job's result shows up.
    for (const second of ['hang', 'unsigned'] as const) {
      let n = 0
      const cut = fakeIo((req, fio) => {
        n++
        if (n === 1) return fakeIde(() => ({ status: 200, body: { job: JOB, state: 'running' } }))(req, fio)
        return second === 'hang' ? 'hang' : { status: 401, headers: {}, text: '{"error":"signature invalid"}' }
      })
      await assert.rejects(callTool(new Link(cut, run, 's1'), 'customization_apply', { id: 'x' }, cut.time + 60_000, WORK_FOLDER), (e: unknown) => {
        assert.ok(e instanceof LinkError)
        assert.equal(e.kind, 'not-reachable')
        assert.match(e.message, /IDE not reachable/)
        assert.match(e.message, new RegExp(`job ${JOB} may still be running in the IDE; call customization_list`))
        return true
      })
      assert.equal(cut.fetchCalls, 2, second)
    }

    // A job id that would need encoding in the path is refused, never sent.
    const odd = fakeIo(fakeIde(() => ({ status: 200, body: { job: 'job/../x', state: 'running' } })))
    await assert.rejects(callTool(new Link(odd, run, 's1'), 'customization_apply', { id: 'x' }, odd.time + 60_000, WORK_FOLDER))
    assert.equal(odd.fetchCalls, 1)
  })
})
