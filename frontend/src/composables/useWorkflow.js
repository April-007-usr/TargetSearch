import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { cancelResearchTask, hasOnlyOmimGap, hasOnlyOmimIdentityGap, incompleteAnalysisReason, pollResearchTask, runIdentityResearch } from '../services/workflow.js'

const savedTaskKey = 'targetsearch:last-task'
const nodeLabels = { BLOCKED: '等待依赖', QUEUED: '等待执行', RUNNING: '执行中', COMPLETED: '已完成', PARTIAL: '部分完成', FAILED: '失败', SKIPPED: '未执行', CANCELLED: '已取消', TIMED_OUT: '超时', INTERRUPTED: '已中断' }

export function useWorkflow() {
  const target = ref('MRGPRX2'), status = ref('idle'), result = ref(null), task = ref(null), taskId = ref(null)
  const error = ref(''), logs = ref([])
  const busy = computed(() => ['running', 'cancelling'].includes(status.value))
  const onlyOmimGap = computed(() => hasOnlyOmimGap(task.value, result.value))
  const onlyOmimIdentityGap = computed(() => hasOnlyOmimIdentityGap(task.value, result.value))
  const incompleteReason = computed(() => ['partial', 'failed'].includes(status.value) ? incompleteAnalysisReason(result.value) : '')
  function displayNodeStatus(node) {
    return node.status === 'PARTIAL' && (onlyOmimGap.value || node.nodeId === 'identity' && onlyOmimIdentityGap.value) ? 'COMPLETED' : node.status
  }
  const completedSteps = computed(() => task.value?.nodes.filter(node => displayNodeStatus(node) === 'COMPLETED').length || 0)
  let controller, generation = 0, cancellationRequested = false
  function log(title, detail) {
    logs.value.push({ title, detail, time: new Date().toLocaleTimeString('zh-CN', { hour12: false }) })
  }
  function remember(id) {
    try { if (id) sessionStorage.setItem(savedTaskKey, id); else sessionStorage.removeItem(savedTaskKey) } catch { /* 存储不可用时仍可运行。 */ }
  }

  async function execute(existingTaskId) {
    if (busy.value) return
    const value = target.value.trim()
    if (!existingTaskId && !/^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/.test(value)) {
      error.value = '请输入 1–80 个字符的人类基因名称，例如 MRGPRX2。'
      return
    }
    const current = ++generation
    controller = new AbortController()
    cancellationRequested = false
    status.value = 'running'; result.value = null; error.value = ''; logs.value = []; task.value = null
    taskId.value = existingTaskId || null
    const seen = new Map()
    log(existingTaskId ? '恢复任务查询' : '提交调研任务', existingTaskId ? `任务 ID：${existingTaskId}` : `靶点：${value}`)
    const options = {
      signal: controller.signal,
      onCreated: async id => {
        if (current !== generation) return
        taskId.value = id; remember(id)
        log('后台任务已创建', `任务 ID：${id}；正在查询执行进度。`)
        if (cancellationRequested) await cancel()
      },
      onProgress: progress => {
        if (current !== generation) return
        task.value = progress; target.value = progress.target; remember(progress.taskId)
        for (const node of progress.nodes) {
          const key = `${node.status}:${node.attempt}`
          if (seen.get(node.nodeId) !== key && (seen.has(node.nodeId) || node.nodeId === 'identity')) {
            log(`${node.nodeName}：${nodeLabels[node.status] || node.status}`, node.message || progress.message)
          }
          seen.set(node.nodeId, key)
        }
      },
    }
    try {
      const response = existingTaskId ? await pollResearchTask(existingTaskId, options) : await runIdentityResearch(value, options)
      if (current !== generation) return
      task.value = response.task; result.value = response.result
      if (response.task.status === 'CANCELLED') status.value = 'stopped'
      else if (onlyOmimGap.value) status.value = 'completed'
      else if (response.task.status === 'PARTIAL' && response.result?.identity) status.value = 'partial'
      else if (response.completed && response.task.status === 'COMPLETED') status.value = 'completed'
      else status.value = 'failed'
      if (status.value === 'failed') error.value = response.result?.analysis?.message || response.task.message || '任务执行失败。'
      log('本次执行结束', onlyOmimGap.value ? '本次已接入步骤已完成；OMIM未成功，详情见数据来源。' : incompleteReason.value || response.task.message)
    } catch (cause) {
      if (current !== generation || cause.name === 'AbortError') return
      status.value = 'failed'
      error.value = cause.name === 'TimeoutError' ? '任务请求超时，可通过“重新查询”继续获取进度。' : cause.message
      log('任务查询失败', `${error.value} ${taskId.value ? `任务 ID：${taskId.value}` : '提交请求不会自动重试。'}`)
      if (cause.httpStatus === 404) remember(null)
    }
  }

  async function cancel() {
    if (!busy.value) return
    const current = generation
    cancellationRequested = true
    status.value = 'cancelling'
    if (!taskId.value) return
    try {
      const cancelled = await cancelResearchTask(taskId.value)
      if (current !== generation) return
      task.value = cancelled; controller?.abort(); status.value = 'stopped'
      log('后台任务已逻辑取消', '不再接收后续结果；已在途的网络调用可能仍需等待超时收尾。')
    } catch (cause) {
      if (current !== generation || !busy.value) return
      cancellationRequested = false; status.value = 'running'
      log('取消尚未确认', cause.httpStatus === 409 ? '任务可能已经结束，继续查询最终结果。' : '继续查询任务状态，可再次尝试取消。')
    }
  }

  function generate() { return execute(null) }
  function resume(id = taskId.value) { if (id) return execute(id) }
  onMounted(() => {
    try { const saved = sessionStorage.getItem(savedTaskKey); if (saved) resume(saved) } catch { /* 可手动生成。 */ }
  })
  // 离开页面只停止轮询，后台任务保留，返回页面后可继续查询。
  onBeforeUnmount(() => { generation++; controller?.abort() })
  return { target, status, result, task, taskId, error, logs, busy, completedSteps, onlyOmimGap, incompleteReason, displayNodeStatus, generate, resume, cancel }
}
