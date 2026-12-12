import test from 'node:test'
import assert from 'node:assert/strict'
import { createRenderer } from 'vue'
import { useWorkflow } from '../src/composables/useWorkflow.js'

const id = 'ui-task'
const result = { requestId: id, target: 'MRGPRX2', identity: { symbol: 'MRGPRX2' }, sources: [], elapsedMs: 10, analysis: { status: 'COMPLETED', answer: '正文' } }
const task = (status = 'PARTIAL') => ({ taskId: id, target: 'MRGPRX2', status, message: '执行说明', nodes: [{ nodeId: 'identity', nodeName: '第一步', status: status === 'PARTIAL' ? 'COMPLETED' : status, attempt: 1 }] })
const response = (body, status = 200) => ({ ok: status < 400, status, json: async () => body })
const renderer = createRenderer({ insert() {}, remove() {}, createElement: () => ({}), createText: () => ({}), createComment: () => ({}), setText() {}, setElementText() {}, parentNode() {}, nextSibling() {}, patchProp() {} })
async function until(predicate) {
  for (let i = 0; i < 100; i++) { if (predicate()) return; await new Promise(resolve => setTimeout(resolve, 10)) }
  assert.fail('state did not settle')
}
async function mounted(fetchImpl, initialSaved, work) {
  const previousFetch = globalThis.fetch, previousStorage = globalThis.sessionStorage
  const values = new Map(initialSaved ? [['targetsearch:last-task', initialSaved]] : [])
  globalThis.fetch = fetchImpl
  globalThis.sessionStorage = { getItem: key => values.get(key) || null, setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key) }
  let ui
  const app = renderer.createApp({ setup() { ui = useWorkflow(); return () => null } })
  app.mount({})
  try { await work(ui, values) }
  finally { app.unmount(); globalThis.fetch = previousFetch; if (previousStorage === undefined) delete globalThis.sessionStorage; else globalThis.sessionStorage = previousStorage }
}

test('new generation reads saved result and renders step completion', async () => {
  const calls = []
  await mounted(async (url, options) => {
    calls.push([url, options.method])
    if (url.endsWith('/result')) return response({ task: task(), result })
    if (options.method === 'POST') return response({ taskId: id }, 202)
    return response(task())
  }, null, async (ui, saved) => {
    await ui.generate()
    assert.equal(ui.status.value, 'partial')
    assert.equal(ui.completedSteps.value, 1)
    assert.equal(ui.result.value.analysis.answer, '正文')
    assert.equal(saved.get('targetsearch:last-task'), id)
    assert.equal(calls.filter(([, method]) => method === 'POST').length, 1)
  })
})

test('refresh resumes the same task without creating a new one', async () => {
  const calls = []
  await mounted(async (url, options) => {
    calls.push(options.method)
    return url.endsWith('/result') ? response({ task: task(), result }) : response(task())
  }, id, async ui => {
    await until(() => ui.status.value === 'partial')
    assert.equal(ui.taskId.value, id)
    assert.ok(calls.every(method => method !== 'POST'))
  })
})

test('a failed branch keeps the successful chapter as partial output', async () => {
  const partialTask = { ...task(), nodes: [
    { nodeId: 'identity', nodeName: '第一步', status: 'FAILED', attempt: 1 },
    { nodeId: 'structure', nodeName: '第三步', status: 'COMPLETED', attempt: 1 },
  ] }
  const partial = { ...result, analysis: { status: 'FAILED', answer: '结构清单', sections: [{ id: '3.1', status: 'COMPLETED' }] } }
  await mounted(async url => url.endsWith('/result') ? response({ task: partialTask, result: partial }) : response(partialTask), id, async ui => {
    await until(() => ui.status.value === 'partial')
    assert.equal(ui.completedSteps.value, 1)
    assert.equal(ui.result.value.analysis.answer, '结构清单')
    assert.equal(ui.error.value, '')
  })
})

test('an OMIM-only gap displays completed nodes and count while retaining the original task and source statuses', async () => {
  const omimTask = { ...task(), nodes: [
    { nodeId: 'identity', status: 'PARTIAL' }, { nodeId: 'biology', status: 'COMPLETED' },
    { nodeId: 'structure', status: 'COMPLETED' }, { nodeId: 'assessment', status: 'SKIPPED' },
  ] }
  const omimResult = { ...result, status: 'PARTIAL', sources: [
    { source: 'omim', status: 'NOT_CONFIGURED', complete: false, records: [], limitations: ['未配置OMIM_API_KEY'] },
    { source: 'uniprot', status: 'SUCCESS', complete: true, records: [{}] },
  ] }
  await mounted(async url => url.endsWith('/result') ? response({ task: omimTask, result: omimResult }) : response(omimTask), id, async ui => {
    await until(() => ui.status.value === 'completed')
    assert.equal(ui.onlyOmimGap.value, true)
    assert.equal(ui.completedSteps.value, 3)
    assert.equal(ui.displayNodeStatus(ui.task.value.nodes[0]), 'COMPLETED')
    assert.equal(ui.task.value.status, 'PARTIAL')
    assert.equal(ui.task.value.nodes[0].status, 'PARTIAL')
    assert.equal(ui.result.value.sources[0].status, 'NOT_CONFIGURED')
    assert.deepEqual(ui.result.value.sources[0].limitations, ['未配置OMIM_API_KEY'])
    assert.equal(ui.logs.value.at(-1).detail, '本次已接入步骤已完成；OMIM未成功，详情见数据来源。')
  })
})

test('OMIM is still ignored as a source gap but a real second-chapter model failure stays visible', async () => {
  const latest = { ...task(), nodes: [{ nodeId: 'identity', status: 'PARTIAL' }, { nodeId: 'biology', status: 'PARTIAL' }, { nodeId: 'structure', status: 'COMPLETED' }] }
  const failed = { ...result, sources: [{ source: 'omim', status: 'NOT_CONFIGURED', complete: false },
    ...['hgnc','uniprot','ensembl','interpro','open-targets','open-targets-genetics','gwas','clinvar'].map(source => ({ source, status: 'SUCCESS', complete: true }))],
    analysis: { status: 'FAILED', answer: '已保留统计表', sections: [...['1.1','1.2','1.3'].map(id => ({ id, status: 'COMPLETED' })),
      ...['2.1','2.2','2.3'].map(id => ({ id, status: 'FAILED', message: '模型未返回约定的章节JSON对象' }))] } }
  await mounted(async url => url.endsWith('/result') ? response({ task: latest, result: failed }) : response(latest), id, async ui => {
    await until(() => ui.status.value === 'partial')
    assert.equal(ui.onlyOmimGap.value, false)
    assert.equal(ui.incompleteReason.value, '未完成章节：2.1、2.2、2.3。模型未返回约定的章节JSON对象')
    assert.equal(ui.logs.value.at(-1).detail, ui.incompleteReason.value)
    assert.equal(ui.result.value.sources[0].status, 'NOT_CONFIGURED')
    assert.equal(ui.displayNodeStatus(ui.task.value.nodes[0]), 'COMPLETED')
    assert.equal(ui.displayNodeStatus(ui.task.value.nodes[1]), 'PARTIAL')
    assert.equal(ui.completedSteps.value, 2)
  })
})

test('cancelling during submission waits for ID then cancels the actual backend task', async () => {
  let finishSubmit
  const calls = []
  await mounted(async (url, options) => {
    calls.push(url)
    if (url.endsWith('/cancel')) return response(task('CANCELLED'))
    assert.equal(options.method, 'POST')
    return new Promise(resolve => { finishSubmit = resolve })
  }, null, async ui => {
    const generated = ui.generate()
    await ui.cancel()
    assert.equal(ui.status.value, 'cancelling')
    finishSubmit(response({ taskId: id }, 202))
    await generated
    assert.equal(ui.status.value, 'stopped')
    assert.equal(ui.task.value.status, 'CANCELLED')
    assert.deepEqual(calls, ['/api/research/tasks', `/api/research/tasks/${id}/cancel`])
  })
})

test('running cancellation aborts polling only after backend confirms it', async () => {
  await mounted(async (url, options) => {
    if (url.endsWith('/cancel')) return response(task('CANCELLED'))
    if (options.method === 'POST') return response({ taskId: id }, 202)
    return response(task('RUNNING'))
  }, null, async ui => {
    const generated = ui.generate()
    await until(() => ui.task.value?.status === 'RUNNING')
    await ui.cancel(); await generated
    assert.equal(ui.status.value, 'stopped')
    assert.equal(ui.busy.value, false)
  })
})
