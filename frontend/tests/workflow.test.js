import test from 'node:test'
import assert from 'node:assert/strict'
import { runIdentityResearch } from '../src/services/workflow.js'

const result = { requestId: 'test-request', identity: { symbol: 'MRGPRX2' }, status: 'PARTIAL', sources: [{ source: 'omim', status: 'NOT_CONFIGURED', records: [] }], analysis: { status: 'COMPLETED', answer: '第一步分析' } }
const response = (body, status = 200) => ({ ok: status < 400, status, json: async () => body })

test('one generation submits the first-step workflow once, including trimmed input', async () => {
  const calls = []
  const answer = await runIdentityResearch(' MRGPRX2 ', { fetchImpl: async (...args) => { calls.push(args); return response(result) } })
  assert.equal(calls.length, 1)
  assert.equal(calls[0][0], '/api/research/identity/collect')
  assert.equal(calls[0][1].method, 'POST')
  assert.deepEqual(JSON.parse(calls[0][1].body), { target: 'MRGPRX2' })
  assert.equal(answer.completed, true)
  assert.equal(answer.result.status, 'PARTIAL')
})
test('model failure preserves collected data without marking the step complete', async () => {
  const partial = { ...result, analysis: { status: 'FAILED', answer: '', message: '模型错误' } }
  const answer = await runIdentityResearch('MRGPRX2', { fetchImpl: async () => response(partial, 502) })
  assert.equal(answer.completed, false)
  assert.equal(answer.result, partial)
  assert.equal(answer.httpStatus, 502)
})
test('unresolved identity and empty model answer cannot become completed', async () => {
  for (const body of [{ ...result, identity: null, analysis: null }, { ...result, analysis: { status: 'COMPLETED', answer: '  ' } }]) {
    assert.equal((await runIdentityResearch('MRGPRX2', { fetchImpl: async () => response(body) })).completed, false)
  }
})
test('invalid input makes no request', async () => {
  let calls = 0
  await assert.rejects(runIdentityResearch('INVALID OR QUERY', { fetchImpl: async () => { calls++; return response(result) } }))
  assert.equal(calls, 0)
})
test('bad backend response surfaces an error', async () => {
  await assert.rejects(runIdentityResearch('MRGPRX2', { fetchImpl: async () => response({ message: '服务不可用' }, 503) }), /服务不可用/)
})
