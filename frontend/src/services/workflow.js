const base = (import.meta.env?.VITE_API_BASE_URL || '/api').replace(/\/$/, '')
const terminalStatuses = new Set(['COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED'])
const taskStatuses = new Set(['QUEUED', 'RUNNING', ...terminalStatuses])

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
