import { computed, onBeforeUnmount, ref } from 'vue'
import { createDemoReport, researchSteps } from '../data/demo'
import { generateResearch, isMockMode } from '../services/research'

export function useResearch() {
  const target = ref('MRGPRX2')
  const report = ref(isMockMode ? createDemoReport() : null)
  const status = ref('idle')
  const progress = ref(0)
  const currentStep = ref(-1)
  const currentMessage = ref('准备开始调研')
  const error = ref('')
  const logs = ref([])
  const busy = computed(() => status.value === 'running')
  const lastCompletedAt = ref('')
  const taskId = ref('')
  const receipt = ref(null)
  const executionMode = ref(isMockMode ? 'mock' : null)
  let controller

  async function generate() {
    if (busy.value) return
    const value = target.value.trim()
    if (!value || value.length > 80) {
      error.value = '请输入 1–80 个字符的靶点名称。'
      return
    }
    controller = new AbortController()
    status.value = 'running'
    error.value = ''
    progress.value = 0
    currentStep.value = 0
    logs.value = []
    taskId.value = ''
    receipt.value = null
    executionMode.value = isMockMode ? 'mock' : null
    const startedAt = new Date().toLocaleTimeString('zh-CN', { hour12: false })
    const creationLog = { title: isMockMode ? '前端模拟流程开始' : '正在提交调研请求', detail: `输入靶点：${value}`, time: startedAt }
    logs.value.push(creationLog)
    let loggedStep = -1
    try {
      const result = await generateResearch(value, {
        signal: controller.signal,
        onCreated(id) {
          taskId.value = id
          creationLog.title = '请求已完成'
          creationLog.detail = `输入靶点：${value}；请求 ID：${id}`
          logs.value = [creationLog]
        },
        onProgress(update) {
          if (update.mode) executionMode.value = update.mode
          currentStep.value = update.step
          progress.value = update.progress
          currentMessage.value = update.message
          if (Array.isArray(update.steps) && update.steps.length) {
            logs.value = [creationLog, ...update.steps.map((step) => ({
              title: `${step.name} · ${{ RUNNING: '处理中', COMPLETED: '已完成', FAILED: '失败' }[step.status] || step.status}`,
              detail: [step.message, step.prompt ? `提问：${step.prompt}` : (update.simulated ? '演示步骤：未调用模型，无实际提问。' : ''), step.elapsedMs != null ? `耗时 ${step.elapsedMs} ms` : ''].filter(Boolean).join('\n'),
              simulated: update.simulated,
              status: step.status,
              time: new Date(step.finishedAt || step.startedAt).toLocaleTimeString('zh-CN', { hour12: false }),
            }))]
            loggedStep = update.step
          } else if (update.step !== loggedStep) {
            logs.value.push({ title: update.message, detail: update.prompt || '后端未提供该步骤提示词。', simulated: update.simulated, time: new Date().toLocaleTimeString('zh-CN', { hour12: false }) })
            loggedStep = update.step
          }
        },
      })
      if (result.status === 'COMPLETED' && typeof result.answer === 'string') {
        receipt.value = result
        report.value = null
        status.value = 'completed'
        currentStep.value = researchSteps.length
        progress.value = 100
        currentMessage.value = result.message
        lastCompletedAt.value = new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false })
        logs.value.push({ title: 'DeepSeek 调用完成', detail: `耗时 ${result.elapsedMs} ms；未执行联网检索。`, time: lastCompletedAt.value })
        return
      }
      report.value = result
      executionMode.value = result.mode
      status.value = 'completed'
      progress.value = 100
      currentStep.value = researchSteps.length
      currentMessage.value = result.mode === 'mock' ? '演示流程已完成' : '报告已生成'
      lastCompletedAt.value = new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false })
      logs.value.push({ title: currentMessage.value, detail: result.mode === 'mock' ? '已返回演示报告，未执行真实调研。' : '报告已返回，请人工核验关键结论。', time: lastCompletedAt.value })
    } catch (cause) {
      const cancelled = cause.name === 'AbortError'
      status.value = cancelled ? 'idle' : 'failed'
      currentMessage.value = cancelled ? '已停止等待' : '生成失败'
      error.value = cancelled ? '' : (cause.name === 'TimeoutError' ? '接口请求超时，请检查后端服务。' : cause.message)
      logs.value.push({ title: currentMessage.value, detail: cancelled ? '已取消前端等待；真实模式下不代表后端任务终止。' : error.value, time: new Date().toLocaleTimeString('zh-CN', { hour12: false }) })
    }
  }

  function cancel() { controller?.abort() }
  onBeforeUnmount(cancel)
  return { target, report, receipt, status, progress, currentStep, currentMessage, error, logs, busy, lastCompletedAt, taskId, executionMode, generate, cancel }
}
