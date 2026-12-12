import test from 'node:test'
import assert from 'node:assert/strict'
import { runIdentityResearch, pollResearchTask, cancelResearchTask, hasOnlyOmimGap, hasOnlyOmimIdentityGap, incompleteAnalysisReason } from '../src/services/workflow.js'

const id = 'test-task'
const result = { requestId: id, identity: { symbol: 'MRGPRX2' }, status: 'PARTIAL', sources: [{ source: 'omim', status: 'NOT_CONFIGURED', records: [] }], analysis: { status: 'COMPLETED', answer: '第一步分析' } }
const task = (status = 'PARTIAL') => ({ taskId: id, target: 'MRGPRX2', status, message: '执行说明', nodes: [{ nodeId: 'identity', nodeName: '靶点身份与可药性', status: status === 'RUNNING' ? 'RUNNING' : 'PARTIAL', attempt: 1 }] })
const response = (body, status = 200) => ({ ok: status < 400, status, json: async () => body })
function sequence(bodies, calls = []) {
  return async (url, options) => {
    calls.push([url, options])
    assert.ok(bodies.length, `unexpected request: ${url}`)
    return bodies.shift()
  }
}

test('OMIM alone can be excluded from completion display without masking model or other source failures', () => {
  const snapshot = { ...task(), nodes: [
    { nodeId: 'identity', status: 'PARTIAL' }, { nodeId: 'biology', status: 'COMPLETED' },
    { nodeId: 'structure', status: 'COMPLETED' }, { nodeId: 'indication', status: 'SKIPPED' },
  ] }
  const collected = { ...result, sources: [
    { source: 'omim', status: 'NOT_CONFIGURED', complete: false, records: [] },
    { source: 'uniprot', status: 'SUCCESS', complete: true, records: [{}] },
    { source: 'pubmed-annual', status: 'SUCCESS', complete: true, records: [{}] },
  ], analysis: { ...result.analysis, sections: [{ id: '1.1', status: 'COMPLETED' }] } }
  const before = JSON.stringify({ snapshot, collected })
  assert.equal(hasOnlyOmimGap(snapshot, collected), true)
  assert.equal(hasOnlyOmimGap(snapshot, { ...collected, sources: [{ ...collected.sources[0], status: 'FAILED' }, ...collected.sources.slice(1)] }), true)
  for (const source of [
    { source: 'pubmed-annual', status: 'FAILED', complete: false },
    { source: 'rcsb', status: 'SUCCESS', complete: false },
    { source: 'another-optional-source', status: 'NOT_CONFIGURED', complete: false },
  ]) assert.equal(hasOnlyOmimGap(snapshot, { ...collected, sources: [...collected.sources, source] }), false)
  assert.equal(hasOnlyOmimGap(snapshot, { ...collected, analysis: { status: 'FAILED', answer: '保留正文' } }), false)
  assert.equal(hasOnlyOmimGap(snapshot, { ...collected, analysis: { status: 'COMPLETED', answer: '' } }), false)
  assert.equal(hasOnlyOmimGap(snapshot, { ...collected, analysis: { ...collected.analysis, sections: [{ id: '2.1', status: 'FAILED' }] } }), false)
  assert.equal(hasOnlyOmimGap({ ...snapshot, nodes: [...snapshot.nodes, { nodeId: 'competition', status: 'FAILED' }] }, collected), false)
  assert.equal(hasOnlyOmimGap({ ...snapshot, status: 'CANCELLED' }, collected), false)
  assert.equal(hasOnlyOmimGap(snapshot, { ...collected, sources: collected.sources.slice(1) }), false)
  assert.equal(JSON.stringify({ snapshot, collected }), before)
})

test('explicitly bounded PubMed candidates do not turn an OMIM-only exception into a failure', () => {
  const snapshot = { ...task(), nodes: [{ nodeId: 'identity', status: 'PARTIAL' }, { nodeId: 'biology', status: 'PARTIAL' }] }
  const candidate = { source: 'pubmed-search', status: 'SUCCESS', complete: false, total: 581,
    records: [{ pmid: '101' }, { pmid: '102' }], metadata: { maxResults: 2 } }
  const collected = { ...result, sources: [{ source: 'omim', status: 'FAILED', complete: false }, candidate] }
  assert.equal(hasOnlyOmimGap(snapshot, collected), true)
  assert.equal(hasOnlyOmimGap(snapshot, { ...collected, sources: [collected.sources[0], { ...candidate, records: [{}] }] }), false)
  assert.equal(hasOnlyOmimGap(snapshot, { ...collected, sources: [collected.sources[0], { ...candidate, metadata: {} }] }), false)
  assert.equal(hasOnlyOmimGap({ ...snapshot, nodes: [...snapshot.nodes, { nodeId: 'structure', status: 'PARTIAL' }] }, collected), false)
})

test('a model formatting failure reports the affected chapters rather than blaming OMIM', () => {
  const analysis = { status: 'FAILED', answer: '保留年度表', sections: ['2.1','2.2','2.3'].map(id =>
    ({ id, status: 'FAILED', message: '模型未返回约定的章节JSON对象' })) }
  assert.equal(incompleteAnalysisReason({ ...result, analysis }), '未完成章节：2.1、2.2、2.3。模型未返回约定的章节JSON对象')
  assert.equal(incompleteAnalysisReason(result), '')
  assert.equal(incompleteAnalysisReason(null), '')
})

test('OMIM cannot downgrade a completed first chapter when a different chapter fails', () => {
  const scoped = { ...result, sources: [{ source: 'omim', status: 'NOT_CONFIGURED', complete: false },
    ...['hgnc','uniprot','ensembl','interpro','open-targets','open-targets-genetics','gwas','clinvar'].map(source => ({ source, status: 'SUCCESS', complete: true }))],
    analysis: { status: 'FAILED', answer: '保留第一章', sections: [...['1.1','1.2','1.3'].map(id => ({ id, status: 'COMPLETED' })), { id: '2.1', status: 'FAILED' }] } }
  assert.equal(hasOnlyOmimIdentityGap(task(), scoped), true)
  assert.equal(hasOnlyOmimGap(task(), scoped), false)
  const actualFailure = { ...scoped, sources: scoped.sources.map(source => source.source === 'clinvar' ? { ...source, status: 'FAILED', complete: false } : source) }
  assert.equal(hasOnlyOmimIdentityGap(task(), actualFailure), false)
  assert.equal(hasOnlyOmimIdentityGap(task(), { ...scoped, analysis: { ...scoped.analysis, sections: [{ id: '1.1', status: 'FAILED' }] } }), false)
})

test('submits once, polls real state and fetches result with the same task ID', async () => {
  const calls = [], progress = [], created = []
  const answer = await runIdentityResearch(' MRGPRX2 ', { pollIntervalMs: 0, onCreated: value => created.push(value), onProgress: value => progress.push(value.status), fetchImpl: sequence([
    response({ taskId: id }, 202), response(task('QUEUED')), response(task('RUNNING')), response(task()), response({ task: task(), result }),
  ], calls) })
  assert.deepEqual(calls.map(([url, options]) => [url, options.method || 'GET']), [
    ['/api/research/tasks', 'POST'], [`/api/research/tasks/${id}`, 'GET'], [`/api/research/tasks/${id}`, 'GET'], [`/api/research/tasks/${id}`, 'GET'], [`/api/research/tasks/${id}/result`, 'GET'],
  ])
  assert.deepEqual(JSON.parse(calls[0][1].body), { target: 'MRGPRX2' })
  assert.deepEqual(created, [id])
  assert.ok(progress.includes('QUEUED') && progress.includes('RUNNING'))
  assert.equal(answer.completed, true)
  assert.equal(answer.result, result)
})

test('model failures and partial chapter text remain available', async () => {
  const partial = { ...result, analysis: { status: 'FAILED', answer: '成功的小节', sections: [{ id: '1.1', status: 'COMPLETED' }] } }
  const answer = await pollResearchTask(id, { fetchImpl: sequence([response(task()), response({ task: task(), result: partial })]) })
  assert.equal(answer.completed, false)
  assert.equal(answer.result, partial)
})

test('identity failure preserves diagnostic data and empty answers cannot complete', async () => {
  for (const body of [{ ...result, identity: null, analysis: null }, { ...result, analysis: { status: 'COMPLETED', answer: ' ' } }]) {
    const answer = await pollResearchTask(id, { fetchImpl: sequence([response(task('FAILED')), response({ task: task('FAILED'), result: body })]) })
    assert.equal(answer.completed, false)
    assert.equal(answer.result, body)
  }
})

test('cancelled or rejected task can end without an analysis result', async () => {
  for (const status of ['CANCELLED', 'FAILED', 'INTERRUPTED']) {
    const answer = await pollResearchTask(id, { fetchImpl: sequence([response(task(status)), response({ task: task(status), result: null })]) })
    assert.equal(answer.completed, false)
    assert.equal(answer.result, null)
    assert.equal(answer.task.status, status)
  }
})

test('invalid input and pre-aborted request submit nothing', async () => {
  let calls = 0
  const fetchImpl = async () => { calls++; throw new Error('unexpected request') }
  await assert.rejects(runIdentityResearch('INVALID OR QUERY', { fetchImpl }))
  const controller = new AbortController(); controller.abort()
  await assert.rejects(runIdentityResearch('MRGPRX2', { fetchImpl, signal: controller.signal }), { name: 'AbortError' })
  assert.equal(calls, 0)
})

test('query errors do not resubmit the task', async () => {
  const calls = []
  await assert.rejects(runIdentityResearch('MRGPRX2', { fetchImpl: sequence([response({ taskId: id }, 202), response({ message: '服务不可用' }, 503)], calls) }), /服务不可用/)
  assert.equal(calls.filter(([, options]) => options.method === 'POST').length, 1)
})

test('resume only reads an existing task', async () => {
  const calls = []
  await pollResearchTask(id, { fetchImpl: sequence([response(task()), response({ task: task(), result })], calls) })
  assert.ok(calls.every(([, options]) => !options.method))
})

test('cancel invokes the backend and exposes cancellation conflicts', async () => {
  const calls = []
  assert.equal((await cancelResearchTask(id, { fetchImpl: sequence([response(task('CANCELLED'))], calls) })).status, 'CANCELLED')
  assert.equal(calls[0][0], `/api/research/tasks/${id}/cancel`)
  assert.equal(calls[0][1].method, 'POST')
  await assert.rejects(cancelResearchTask(id, { fetchImpl: async () => response({ message: '任务状态已变化' }, 409) }), error => error.httpStatus === 409)
})

test('rejects missing results, mismatched IDs and invalid backend state', async () => {
  await assert.rejects(pollResearchTask(id, { fetchImpl: sequence([response(task()), response({ task: task(), result: null })]) }), /结果缺失/)
  await assert.rejects(pollResearchTask(id, { fetchImpl: async () => response({ ...task(), taskId: 'wrong' }) }), /状态无效/)
  await assert.rejects(pollResearchTask(id, { fetchImpl: sequence([response(task()), response({ task: task(), result: { ...result, requestId: 'wrong' } })]) }), /结果无效/)
})

test('stopping a polling loop aborts the wait without any resubmission', async () => {
  const controller = new AbortController()
  const calls = []
  await assert.rejects(pollResearchTask(id, { signal: controller.signal, onProgress: () => controller.abort(), fetchImpl: sequence([response(task('RUNNING'))], calls) }), { name: 'AbortError' })
  assert.equal(calls.length, 1)
})
