import { computed, onBeforeUnmount, ref } from 'vue'
import { runIdentityResearch } from '../services/workflow'

export function useWorkflow() {
  const target = ref('MRGPRX2')
  const status = ref('idle')
  const result = ref(null)
  const error = ref('')
  const logs = ref([])
  const busy = computed(() => status.value === 'running')
  const completedSteps = computed(() => status.value === 'completed' ? 1 : 0)
  let controller
  function log(title, detail) {
    logs.value.push({ title, detail, time: new Date().toLocaleTimeString('zh-CN', { hour12: false }) })
  }
  async function generate() {
    if (busy.value) return
    const value = target.value.trim()
    if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/.test(value)) {
      error.value = '请输入 1–80 个字符的人类基因名称，例如 MRGPRX2。'
      return
    }
    controller = new AbortController()
    status.value = 'running'
    result.value = null
    error.value = ''
    logs.value = []
    log('开始执行第一步', `靶点：${value}；正在核验身份、采集官方数据并生成分析。`)
    try {
      const response = await runIdentityResearch(value, { signal: controller.signal })
      result.value = response.result
      status.value = response.completed ? 'completed' : 'failed'
      if (response.completed) {
        log('第一步已完成', `请求 ID：${response.result.requestId}；耗时 ${response.result.elapsedMs} ms。`)
        log('本次执行结束', '已完成第 1 步；第 2–7 步尚未接入，本次结果仅覆盖靶点身份与可药性。')
      } else {
        error.value = response.result.analysis?.message || response.result.message || '第一步执行失败。'
        log('第一步执行失败', `${error.value} 已返回的数据保留在结果中。`)
      }
    } catch (cause) {
      if (cause.name === 'AbortError') {
        status.value = 'stopped'
        log('已停止等待', '已停止前端等待；后端采集或模型调用可能仍在执行。')
      } else {
        status.value = 'failed'
        error.value = cause.name === 'TimeoutError' ? '等待结果超时，请检查后端服务。' : cause.message
        log('执行失败', error.value)
      }
    }
  }
  function cancel() { controller?.abort() }
  onBeforeUnmount(cancel)
  return { target, status, result, error, logs, busy, completedSteps, generate, cancel }
}
