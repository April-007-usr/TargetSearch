<script setup>
import { onBeforeUnmount, ref } from 'vue'

const props = defineProps({ target: { type: String, required: true }, disabled: Boolean })
const emit = defineEmits(['busy-change'])
const result = ref(null)
const loading = ref(false)
const error = ref('')
const names = { hgnc: 'HGNC', uniprot: 'UniProt', ensembl: 'Ensembl', interpro: 'InterPro', 'open-targets': 'Open Targets', gwas: 'GWAS Catalog', omim: 'OMIM', clinvar: 'ClinVar' }
const statuses = { SUCCESS: '成功', NO_HITS: '查询无命中', FAILED: '采集失败', NOT_CONFIGURED: '未配置' }
let controller

async function collect() {
  if (props.disabled || loading.value) return
  const target = props.target.trim()
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/.test(target)) {
    error.value = '请输入人类标准基因名或别名，例如 MRGPRX2。'
    return
  }
  controller = new AbortController()
  result.value = null
  loading.value = true
  error.value = ''
  emit('busy-change', true)
  try {
    const base = (import.meta.env.VITE_API_BASE_URL || '/api').replace(/\/$/, '')
    const response = await fetch(`${base}/research/identity/collect`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ target }),
      signal: AbortSignal.any([controller.signal, AbortSignal.timeout(300000)]),
    })
    const body = await response.json().catch(() => null)
    if (!body || !Array.isArray(body.sources)) throw new Error(body?.message || `采集请求失败（HTTP ${response.status}）`)
    result.value = body
    if (!response.ok) error.value = body.message || '身份核验未通过，已停止后续采集。'
  } catch (cause) {
    error.value = cause.name === 'AbortError' ? '已停止前端等待；不代表后端采集已经终止。'
      : cause.name === 'TimeoutError' ? '采集等待超时，请检查后端网络和来源接口。' : cause.message
  } finally {
    loading.value = false
    emit('busy-change', false)
  }
}

function download() {
  if (!result.value) return
  const url = URL.createObjectURL(new Blob([JSON.stringify(result.value, null, 2)], { type: 'application/json;charset=utf-8' }))
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = `${result.value.requestId}-identity-collection.json`
  anchor.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
onBeforeUnmount(() => controller?.abort())
</script>

<template>
  <section class="collection-card" aria-labelledby="collection-title" :aria-busy="loading">
    <div class="collection-heading">
      <div><h2 id="collection-title">第一步 · 身份核验、采集与分析</h2><p>使用上方靶点名称，先核验身份、采集官方 API，再由 DeepSeek 基于证据分析写作。</p></div>
      <button class="button button-primary" :disabled="disabled || loading" @click="collect">{{ loading ? '正在采集并分析…' : '采集并生成第一步分析' }}</button>
    </div>
    <p v-if="loading" class="collection-wait" role="status">正在依次完成身份核验、官方 API 采集和 DeepSeek 分析；同步请求期间请等待。</p>
    <button v-if="loading" class="text-button" @click="controller?.abort()">停止等待</button>
    <p v-if="error" class="error-message" role="alert">{{ error }}</p>
    <template v-if="result">
      <div class="collection-summary" role="status"><strong>{{ result.message }}</strong><p>请求 ID：{{ result.requestId }} · 耗时 {{ result.elapsedMs }} ms · {{ result.status }}</p></div>
      <dl v-if="result.identity" class="receipt-details">
        <div><dt>标准基因名</dt><dd>{{ result.identity.symbol }}</dd></div>
        <div><dt>HGNC ID</dt><dd>{{ result.identity.hgncId }}</dd></div>
        <div><dt>Ensembl ID</dt><dd>{{ result.identity.ensemblGeneId }}</dd></div>
        <div><dt>UniProt accession</dt><dd>{{ result.identity.uniprotAccession }}</dd></div>
        <div><dt>物种与审核状态</dt><dd>{{ result.identity.organism }}（{{ result.identity.taxonId }}）· reviewed</dd></div>
      </dl>
      <button class="button button-small" @click="download">下载全部已采集 JSON</button>
      <section v-if="result.analysis" class="collection-analysis" aria-labelledby="analysis-title">
        <h3 id="analysis-title">DeepSeek 证据分析</h3>
        <p>分析状态：{{ result.analysis.status }} · 分析耗时 {{ result.analysis.elapsedMs }} ms</p>
        <p>{{ result.analysis.message }}</p>
        <p v-if="result.analysis.answer" class="collection-answer">{{ result.analysis.answer }}</p>
        <details><summary>查看模型实际输入覆盖</summary>
          <p>模型使用精简字段和有长度上限的记录输入。以下为实际提供数量，原始采集数据保留在下方。</p>
          <ul><li v-for="item in result.analysis.inputCoverage" :key="item.source">{{ names[item.source] || item.source }}：提供 {{ item.providedRecords }} / {{ item.collectedRecords }} 条已采集记录{{ item.limited ? '（输入受限）' : '' }}；{{ item.metadataIncluded ? '包含来源元数据' : '未提供来源元数据' }}</li></ul>
        </details>
      </section>
      <div class="collection-sources">
        <details v-for="source in result.sources" :key="source.source" class="collection-source">
          <summary><strong>{{ names[source.source] || source.source }}</strong><span :class="['collection-badge', source.status]">{{ statuses[source.status] || source.status }}</span><span>{{ source.records.length }} / {{ source.total < 0 ? '未知' : source.total }} 条 · {{ source.complete ? '采集完整' : '采集未完整' }}</span></summary>
          <ul v-if="source.limitations.length"><li v-for="note in source.limitations" :key="note">{{ note }}</li></ul>
          <h3>来源字段与查询口径</h3><pre>{{ JSON.stringify(source.metadata, null, 2) }}</pre>
          <h3>原始记录预览（最多3条，引用为{{ source.source }}:序号，下载包含全部已采集记录）</h3><pre>{{ JSON.stringify(source.records.slice(0, 3), null, 2) }}</pre>
          <h3>查询审计</h3><pre>{{ JSON.stringify(source.requests, null, 2) }}</pre>
        </details>
      </div>
      <ul class="collection-limitations"><li v-for="note in result.limitations" :key="note">{{ note }}</li></ul>
    </template>
  </section>
</template>
