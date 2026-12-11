import { createDemoReport, researchSteps } from '../data/demo'

export const isMockMode = import.meta.env.VITE_USE_MOCK === 'true'
const baseUrl = (import.meta.env.VITE_API_BASE_URL || '/api').replace(/\/$/, '')

function wait(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) return reject(new DOMException('已取消', 'AbortError'))
    const onAbort = () => {
      clearTimeout(timer)
      reject(new DOMException('已取消', 'AbortError'))
    }
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

async function request(path, options = {}) {
  const response = await fetch(`${baseUrl}${path}`, {
    ...options,
    headers: { 'Content-Type': 'application/json', ...options.headers },
    signal: AbortSignal.any([options.signal || new AbortController().signal, AbortSignal.timeout(120000)]),
  })
  const body = await response.json().catch(() => null)
  if (!response.ok) throw new Error(body?.message || `请求失败（HTTP ${response.status}），请检查后端服务。`)
  if (!body) throw new Error('后端未返回有效 JSON，请检查接口地址。')
  return body
}

export async function generateResearch(target, { onProgress, onCreated, signal } = {}) {
  if (isMockMode) {
    if (target.toUpperCase() !== 'MRGPRX2') throw new Error('当前模拟演示仅支持 MRGPRX2。请输入示例靶点；接入后端后可扩展其他靶点。')
    for (const [index, step] of researchSteps.entries()) {
      onProgress?.({ step: index, progress: index * 90, message: step.title, prompt: step.prompt, simulated: true })
      await wait(750, signal)
    }
    return createDemoReport(target.toUpperCase())
  }

  onProgress?.({ step: 0, progress: 0, message: '正在等待 DeepSeek 回答（单次调用）', mode: 'live' })
  const result = await request('/research/tasks', { method: 'POST', body: JSON.stringify({ target }), signal })
  if (result.status !== 'COMPLETED' || !result.requestId || typeof result.answer !== 'string' || !result.answer.trim()) {
    throw new Error('后端未返回有效的模型回答，请确认已重启到当前版本。')
  }
  onCreated?.(result.requestId)
  return result
}

export function reportToMarkdown(report) {
  const sourceLabel = (id) => {
    const index = report.sources.findIndex((source) => source.id === id)
    return index < 0 ? '[待核验]' : `[${index + 1}]`
  }
  const lines = [
    `# ${report.target} 靶点身份与可药性报告`,
    '',
    report.mode === 'mock' ? '> 模拟示例；未查询数据源或调用模型，不构成立项依据。' : '> AI 报告初稿，关键结论需人工核验。',
    '',
    report.summary,
  ]
  for (const chapter of report.chapters) {
    lines.push('', `## ${chapter.label} ${chapter.title}`, `证据状态：${chapter.tag || '待核验'}`)
    if (chapter.sections?.length) {
      for (const section of chapter.sections) {
        lines.push('', `### ${section.title}`)
        for (const p of section.paragraphs) lines.push('', `${p.kind === 'INFERENCE' ? '【推断】' : p.kind === 'LIMITATION' ? '【证据局限】' : ''}${p.text}${p.sourceIds.map(sourceLabel).join(' ')}`)
      }
    } else lines.push(...chapter.bullets.map((bullet) => `- ${bullet}`))
    if (chapter.keyLimitations?.length) lines.push('', '### 主要局限', ...chapter.keyLimitations.map((item) => `- ${item}`))

    if (chapter.sourceIds.length) lines.push('', `来源：${chapter.sourceIds.map(sourceLabel).join('、')}（请结合来源状态核验）`)
    if (chapter.collectionNotes?.length) lines.push('', '### 完整采集记录与缺口', ...chapter.collectionNotes.map((item) => `- ${item}`))
  }
  lines.push('', '## 附录 · 信息来源与人工核验', ...report.sources.map((source) => `- ${sourceLabel(source.id)} ${source.name}：${source.url || '未提供链接'}；${source.status || '待核验'}`), '', ...report.verifications.map((item) => `- ${item.item}：${item.result}`), '', '### AI 与人工修改说明', report.mode === 'mock' ? '本示例由预设模板填充，未调用 AI；流程中展示的是预设提示词。' : '报告由后端 AI 流程生成；请结合过程记录核验。', report.humanNotes || '暂无人工修改记录。')
  return lines.join('\n')
}
