export async function runIdentityResearch(target, { signal, fetchImpl = fetch } = {}) {
  const value = target.trim()
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/.test(value)) {
    throw new Error('请输入 1–80 个字符的人类基因名称，例如 MRGPRX2。')
  }
  const base = (import.meta.env?.VITE_API_BASE_URL || '/api').replace(/\/$/, '')
  const response = await fetchImpl(`${base}/research/identity/collect`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ target: value }),
    signal: AbortSignal.any([signal || new AbortController().signal, AbortSignal.timeout(300000)]),
  })
  const result = await response.json().catch(() => null)
  if (!result?.requestId || !Array.isArray(result.sources)) {
    throw new Error(result?.message || `请求失败（HTTP ${response.status}），请检查后端服务。`)
  }
  // 失败响应中也可能有采集数据，供前端展示。
  const completed = response.ok && Boolean(result.identity) && result.analysis?.status === 'COMPLETED'
    && typeof result.analysis.answer === 'string' && Boolean(result.analysis.answer.trim())
  return { result, completed, httpStatus: response.status }
}
