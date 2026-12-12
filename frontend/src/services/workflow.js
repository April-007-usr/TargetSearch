const base = (import.meta.env?.VITE_API_BASE_URL || '/api').replace(/\/$/, '')
const terminalStatuses = new Set(['COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED'])
const taskStatuses = new Set(['QUEUED', 'RUNNING', ...terminalStatuses])

// 只改变阶段完成的展示，不修改后端任务、来源或章节的真实状态。
export function hasOnlyOmimGap(task, result) {
  if (task?.status !== 'PARTIAL' || !result?.identity || result.analysis?.status !== 'COMPLETED'
    || typeof result.analysis.answer !== 'string' || !result.analysis.answer.trim()
    || !Array.isArray(result.sources) || !Array.isArray(task.nodes)) return false
  if (result.analysis.sections != null && (!Array.isArray(result.analysis.sections)
    || result.analysis.sections.some(section => section.status !== 'COMPLETED'))) return false
  const successful = source => ['SUCCESS', 'NO_HITS'].includes(source.status)
  const omim = result.sources.filter(source => source.source === 'omim')
  const others = result.sources.filter(source => source.source !== 'omim')
  if (!omim.some(source => !successful(source) || !source.complete) || !others.length) return false
  // 明确达到调用方指定的候选数，是有界文献选择；其他来源的截断仍属于采集缺口。
  const boundedCandidates = source => source.source === 'pubmed-search' && source.status === 'SUCCESS'
    && Number.isInteger(source.metadata?.maxResults) && source.metadata.maxResults > 0
    && source.records?.length === source.metadata.maxResults && source.total > source.records.length
  if (others.some(source => !successful(source) || !source.complete && !boundedCandidates(source))) return false
  const selectedPublications = others.some(boundedCandidates)
  return task.nodes.some(node => node.status !== 'SKIPPED') && task.nodes.every(node =>
    ['COMPLETED', 'SKIPPED'].includes(node.status)
    || node.status === 'PARTIAL' && (node.nodeId === 'identity' || node.nodeId === 'biology' && selectedPublications))
}

// 第一章单独判断，不能因为另一个章节失败而让OMIM重新影响第一步。
export function hasOnlyOmimIdentityGap(task, result) {
  if (task?.status !== 'PARTIAL' || !result?.identity || !Array.isArray(result.sources)
    || !Array.isArray(result.analysis?.sections)) return false
  if (!['1.1', '1.2', '1.3'].every(id => result.analysis.sections.some(section => section.id === id && section.status === 'COMPLETED'))) return false
  const successful = source => source.complete && ['SUCCESS', 'NO_HITS'].includes(source.status)
  if (!result.sources.some(source => source.source === 'omim' && !successful(source))) return false
  return ['hgnc', 'uniprot', 'ensembl', 'interpro', 'open-targets', 'open-targets-genetics', 'gwas', 'clinvar'].every(name => {
    const sources = result.sources.filter(source => source.source === name)
    return sources.length === 1 && successful(sources[0])
  })
}

export function incompleteAnalysisReason(result) {
  const analysis = result?.analysis
  if (!analysis) return ''
  const sections = Array.isArray(analysis.sections) ? analysis.sections.filter(section => section.status !== 'COMPLETED') : []
  if (sections.length) {
    const ids = sections.slice(0, 3).map(section => section.id).join('、')
    const messages = [...new Set(sections.map(section => section.message).filter(Boolean))].slice(0, 2).join('；')
    return `未完成章节：${ids}${sections.length > 3 ? '等' : ''}。${messages || '请查看各小节的执行说明。'}`
  }
  return analysis.status !== 'COMPLETED' ? analysis.message || '模型分析未完成，已保留可用结果。' : ''
}

async function request(path, { fetchImpl = fetch, signal, ...options } = {}) {
  const response = await fetchImpl(`${base}/research/tasks${path}`, {
    ...options, headers: { 'Content-Type': 'application/json' }, cache: 'no-store',
    signal: AbortSignal.any([signal || new AbortController().signal, AbortSignal.timeout(15000)]),
  })
  const body = await response.json().catch(() => null)
  if (!response.ok || !body) {
    const error = new Error(body?.message || `任务请求失败（HTTP ${response.status}）`)
    error.httpStatus = response.status
    throw error
  }
  return { body, httpStatus: response.status }
}

function validateTask(task, taskId) {
  if (task?.taskId !== taskId || !taskStatuses.has(task.status) || !Array.isArray(task.nodes)) {
    throw new Error('后端返回的任务状态无效，请检查后端版本。')
  }
  return task
}

function delay(ms, signal) {
  signal?.throwIfAborted()
  return new Promise((resolve, reject) => {
    const onAbort = () => { clearTimeout(timer); reject(signal.reason) }
    const timer = setTimeout(() => { signal?.removeEventListener('abort', onAbort); resolve() }, ms)
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

// 只查询已有任务，不重新提交，也不再次调用模型。
export async function pollResearchTask(taskId, { signal, fetchImpl = fetch, onProgress, pollIntervalMs = 1000 } = {}) {
  if (typeof taskId !== 'string' || !taskId.trim()) throw new Error('任务编号不能为空。')
  const path = `/${encodeURIComponent(taskId)}`
  for (;;) {
    signal?.throwIfAborted()
    const { body } = await request(path, { signal, fetchImpl })
    const task = validateTask(body, taskId)
    onProgress?.(task)
    if (terminalStatuses.has(task.status)) {
      const response = await request(`${path}/result`, { signal, fetchImpl })
      const finalTask = validateTask(response.body.task, taskId)
      if (response.httpStatus !== 202 && terminalStatuses.has(finalTask.status)) {
        const result = response.body.result
        if (result != null && (result.requestId !== taskId || !Array.isArray(result.sources))) throw new Error('后端返回的任务结果无效。')
        if (!result && ['COMPLETED', 'PARTIAL'].includes(finalTask.status)) throw new Error('任务已结束但结果缺失，请重新查询。')
        onProgress?.(finalTask)
        const completed = Boolean(result?.identity) && result.analysis?.status === 'COMPLETED'
          && typeof result.analysis.answer === 'string' && Boolean(result.analysis.answer.trim())
        return { task: finalTask, result: result || null, completed, httpStatus: response.httpStatus }
      }
    }
    await delay(pollIntervalMs, signal)
  }
}

export async function runIdentityResearch(target, { signal, fetchImpl = fetch, onCreated, ...options } = {}) {
  const value = target.trim()
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/.test(value)) throw new Error('请输入 1–80 个字符的人类基因名称，例如 MRGPRX2。')
  signal?.throwIfAborted()
  // 先取回编号再处理取消，避免提交后丢失已创建任务的编号。
  const { body } = await request('', { fetchImpl, method: 'POST', body: JSON.stringify({ target: value }) })
  if (typeof body.taskId !== 'string' || !body.taskId.trim()) throw new Error('后端未返回有效任务编号。')
  await onCreated?.(body.taskId)
  return pollResearchTask(body.taskId, { ...options, signal, fetchImpl })
}

export async function cancelResearchTask(taskId, { fetchImpl = fetch } = {}) {
  const { body } = await request(`/${encodeURIComponent(taskId)}/cancel`, { fetchImpl, method: 'POST' })
  return validateTask(body, taskId)
}
