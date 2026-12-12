<script setup>
import { computed, ref, watch } from 'vue'
import AppIcon from './components/AppIcon.vue'
import ReportContent from './components/ReportContent.vue'
import { useWorkflow } from './composables/useWorkflow'
import { workflowSteps, sourceNames, sourceStatuses } from './data/workflow'
import { createCitationReport } from './services/citations.js'

const { target, status, result, task, taskId, error, logs, busy, completedSteps, onlyOmimGap, incompleteReason, displayNodeStatus, generate, resume, cancel } = useWorkflow()
const activeTab = ref('result')
const sourceQuery = ref('')
const tabs = [{ id: 'result', label: '执行结果', icon: 'file' }, { id: 'sources', label: '数据来源', icon: 'book' }, { id: 'logs', label: '执行记录', icon: 'activity' }]
const sources = computed(() => result.value?.sources || [])
const analysis = computed(() => result.value?.analysis)
const citationReport = computed(() => createCitationReport(result.value))
const filteredSources = computed(() => sources.value.filter(source => `${source.source} ${sourceNames[source.source] || ''}`.toLowerCase().includes(sourceQuery.value.trim().toLowerCase())))
const sourceGaps = computed(() => sources.value.filter(source => !source.complete || ['FAILED', 'NOT_CONFIGURED'].includes(source.status)).length)
const successSources = computed(() => sources.value.filter(source => source.complete && ['SUCCESS', 'NO_HITS'].includes(source.status)).length)
const duration = computed(() => result.value ? `${(result.value.elapsedMs / 1000).toFixed(1)} 秒` : '—')
const statusText = computed(() => ({ idle: '等待开始', running: task.value?.status === 'QUEUED' ? '等待执行' : '正在执行', cancelling: '正在取消', completed: '调研已完成', partial: '调研部分完成', failed: '执行或查询失败', stopped: '已取消' })[status.value])
const stageText = computed(() => status.value === 'cancelling' ? '正在请求取消后台任务' : onlyOmimGap.value ? '本次已接入步骤已完成' : status.value === 'partial' && incompleteReason.value ? '部分章节生成未完成' : task.value?.message || (busy.value ? '正在提交或查询任务' : '准备执行第 1、2、3 / 7 步'))
const stageDescription = computed(() => status.value === 'stopped' ? '后台任务已逻辑取消；在途网络调用可能仍在收尾。' : busy.value ? '身份核验后执行第1、2、3步，页面持续查询进度；刷新后可恢复任务查询。' : status.value === 'partial' ? incompleteReason.value || '已保留本次阶段结果；其余步骤或部分证据仍有缺口，请结合节点状态阅读。' : status.value === 'failed' ? '请查看错误说明，可重新查询已有任务，无需重复生成。' : '当前接入第1、2、3步，其余四步尚未接入。')
const stepLabels = { idle: '待开始', queued: '等待执行', blocked: '等待依赖', running: '执行中', completed: '已完成', partial: '部分完成', failed: '失败', stopped: '已取消', unavailable: '未执行' }
const nodeClasses = { QUEUED: 'queued', BLOCKED: 'blocked', RUNNING: 'running', COMPLETED: 'completed', PARTIAL: 'partial', FAILED: 'failed', CANCELLED: 'stopped', TIMED_OUT: 'failed', INTERRUPTED: 'failed', SKIPPED: 'unavailable' }
function stepStatus(index) {
  const node = task.value?.nodes.find(node => node.nodeId === workflowSteps[index].id)
  return node ? nodeClasses[displayNodeStatus(node)] || 'idle' : index === 0 ? 'idle' : 'unavailable'
}
function showTab(id) { activeTab.value = id; document.getElementById('execution-output')?.scrollIntoView({ behavior: 'smooth', block: 'start' }) }
function download(type) {
  if (!result.value) return
  const isJson = type === 'json'
  const content = isJson ? JSON.stringify(result.value, null, 2) : `# ${result.value.target} · 靶点调研阶段结果\n\n> ${status.value === 'completed' ? '本次已接入步骤已完成。' : '七步流程尚未全部完成，以下为已保留的阶段结果。' }AI 初稿，关键结论需人工核验。\n\n${citationReport.value.markdown || '模型未返回有效分析。'}\n\n## 来源状态\n\n${sources.value.map(source => `- ${sourceNames[source.source]}：${sourceStatuses[source.status]}；${source.complete ? '采集完整' : '采集未完整'}。`).join('\n')}`
  const url = URL.createObjectURL(new Blob([content], { type: isJson ? 'application/json;charset=utf-8' : 'text/markdown;charset=utf-8' }))
  const anchor = document.createElement('a'); anchor.href = url; anchor.download = `${result.value.requestId}.${isJson ? 'json' : 'md'}`; anchor.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
watch(status, () => { activeTab.value = 'result' })
</script>

<template>
  <div class="app-shell workflow-app">
    <a class="skip-link" href="#main">跳转到主要内容</a>
    <aside class="sidebar" aria-label="工作台导航">
      <a class="brand" href="#main"><span class="brand-mark"><AppIcon name="target" :size="26" /></span><span>Target<span class="brand-light">Search</span><small>靶点调研工作台</small></span></a>
      <div class="workspace-label">WORKSPACE <span>研发工作空间</span></div>
      <nav class="main-nav"><button v-for="tab in tabs" :key="tab.id" :class="['nav-item', { active: activeTab === tab.id }]" @click="showTab(tab.id)"><AppIcon :name="tab.icon" :size="18" />{{ tab.label }}<span v-if="tab.id === 'sources' && sources.length" class="nav-count">{{ sources.length }}</span></button></nav>
      <div class="sidebar-divider"></div><div class="section-label">七步调研流程</div><p class="sidebar-empty">从靶点身份到综合评估，逐步归集证据与结论。</p><div class="sidebar-coverage"><strong>{{ completedSteps }}<span> / 7</span></strong><small>本次已完成步骤</small></div>
      <div class="sidebar-bottom"><div class="evidence-note"><AppIcon name="shield" :size="20" /><strong>依据证据，保留不确定性</strong><p>来源失败、缺少授权与证据不足会分别标明。</p></div><div class="workspace-user"><span class="avatar">研</span><span>研发评估工作空间<small>TargetSearch · v0.1</small></span></div></div>
    </aside>

    <main id="main" class="main-content">
      <header class="topbar"><div class="breadcrumb">工作空间 <AppIcon name="chevron" :size="13" /><span>靶点调研</span></div><span class="mode-pill live"><span></span>官方数据 · AI 辅助分析</span></header>
      <div class="page-content">
        <section class="page-heading"><div><div class="eyebrow">TARGET RESEARCH WORKSPACE</div><h1>从一个靶点，开始完整调研<span>。</span></h1><p>输入靶点名称，查看执行步骤与本次调研结果。</p></div><span class="heading-tag"><AppIcon name="flask" :size="17" /> 七步调研流程</span></section>
        <section class="input-card" aria-labelledby="research-title">
          <div class="input-heading"><h2 id="research-title"><AppIcon name="search" :size="19" />开启靶点调研</h2><span>API 优先 · 先采后写</span></div>
          <form class="research-form" @submit.prevent="generate"><div class="target-field"><label for="target-input">靶点名称 <span aria-hidden="true">*</span></label><div class="target-input-wrap"><AppIcon name="target" :size="20" /><input id="target-input" v-model="target" :disabled="busy" required maxlength="80" autocomplete="off" placeholder="输入标准基因名，如 MRGPRX2" :aria-invalid="Boolean(error)" :aria-describedby="error ? 'generation-error' : 'target-help'" /></div></div><button class="button button-primary generate-button" type="submit" :disabled="busy"><AppIcon :name="busy ? 'refresh' : 'spark'" :class="{ spinning: busy }" :size="19" />{{ busy ? '正在生成…' : '开始生成' }}</button></form>
          <div id="target-help" class="input-footnote"><span>当前支持人类基因标准名称、别名或旧名称。</span><span>示例：<button class="example-button" :disabled="busy" @click="target = 'MRGPRX2'">MRGPRX2</button></span></div><p v-if="error" id="generation-error" class="error-message" role="alert"><AppIcon name="info" :size="18" />{{ error }}</p>
        </section>

        <section class="workflow-card" aria-labelledby="workflow-title" :aria-busy="busy">
          <div class="workflow-heading"><div><div class="eyebrow">EXECUTION PROGRESS</div><h2 id="workflow-title">七步执行进度</h2></div><span :class="['status-badge', status]"><span class="status-dot"></span>{{ statusText }}</span></div>
          <div class="current-stage" role="status" aria-live="polite"><div><strong>{{ stageText }}</strong><p>{{ stageDescription }}</p><p v-if="taskId">任务 ID：<code>{{ taskId }}</code></p></div><button v-if="busy" class="text-button" :disabled="status === 'cancelling'" @click="cancel">{{ status === 'cancelling' ? '正在取消…' : '取消任务' }}</button><div v-else><button v-if="taskId" class="text-button" @click="resume()">重新查询</button><span class="step-count">{{ completedSteps }}<span> / 7</span></span></div></div>
          <ol class="workflow-steps" aria-label="七步调研状态"><li v-for="(step, index) in workflowSteps" :key="step.id" :class="['workflow-step', stepStatus(index)]" :aria-current="stepStatus(index) === 'running' ? 'step' : undefined"><div class="step-top"><span class="step-number"><AppIcon v-if="stepStatus(index) === 'completed'" name="check" :size="17" /><AppIcon v-else-if="stepStatus(index) === 'failed'" name="close" :size="17" /><span v-else>{{ index + 1 }}</span></span><span class="step-state">{{ stepLabels[stepStatus(index)] }}</span></div><h3>{{ step.title }}</h3><p>{{ step.detail }}</p></li></ol>
          <p class="scope-note"><AppIcon name="info" :size="16" />当前已接入第1、2、3步，身份核验后并行执行；其余四步待接入。</p>
        </section>

        <section id="execution-output" class="output-section" aria-labelledby="output-title">
          <div class="output-heading"><div><div class="eyebrow">RESEARCH OUTPUT</div><h2 id="output-title">本次执行结果</h2></div><div v-if="result" class="result-actions"><button class="button button-small" :disabled="!analysis?.answer" @click="download('markdown')"><AppIcon name="file" :size="16" />导出正文</button><button class="button button-small" @click="download('json')"><AppIcon name="download" :size="16" />下载完整数据</button></div></div>
          <div class="output-tabs" role="tablist" aria-label="执行结果视图"><button v-for="tab in tabs" :id="`tab-${tab.id}`" :key="tab.id" :class="{ active: activeTab === tab.id }" role="tab" :aria-selected="activeTab === tab.id" :aria-controls="`panel-${tab.id}`" @click="activeTab = tab.id"><AppIcon :name="tab.icon" :size="17" />{{ tab.label }}<span v-if="tab.id === 'sources' && sources.length">{{ sources.length }}</span></button></div>
          <section v-if="activeTab === 'result'" id="panel-result" role="tabpanel" aria-labelledby="tab-result">
            <div v-if="!result" class="empty-state"><span class="empty-icon"><AppIcon :name="busy ? 'clock' : status === 'failed' ? 'info' : 'file'" :size="32" /></span><h3>{{ busy ? '正在执行调研任务，请稍候' : status === 'failed' ? '本次执行未返回结果' : status === 'stopped' ? '任务已取消' : '你的调研结果将在这里呈现' }}</h3><p>{{ busy ? '完成身份核验、官方数据采集与分析后，会自动显示本次结果。' : status === 'failed' ? '查看上方错误说明，检查后端服务后可重新点击“开始生成”。' : status === 'stopped' ? '不再接收后续结果；再次生成会创建新的后台任务。' : '输入靶点名称，点击“开始生成”，即可启动调研。' }}</p><div v-if="busy" class="indeterminate-progress" aria-hidden="true"><span></span></div></div>
            <div v-else class="result-layout"><article class="report-card"><div class="report-heading"><div><span class="eyebrow">STEPS 01 / 02 / 03</span><h3>{{ result.target }}<span>阶段调研结果</span></h3></div><span :class="['status-badge', status]">{{ status === 'completed' ? '阶段结果' : '部分结果已保留' }}</span></div><p class="report-disclosure">{{ analysis?.answer ? 'AI 分析初稿 · 关键内容需结合原始证据人工核验' : '本次未生成有效分析正文，已采集数据可在“数据来源”中查看。' }}</p><ul v-if="analysis?.sections?.length" class="section-results" aria-label="小节生成状态"><li v-for="section in analysis.sections" :key="section.id"><strong>{{ section.title }}</strong><span :class="['status-badge', section.status === 'COMPLETED' ? 'completed' : 'failed']">{{ section.status === 'COMPLETED' ? '已完成' : section.status === 'TIMED_OUT' ? '超时' : '失败' }}</span><p v-if="section.status !== 'COMPLETED'">{{ section.message }}</p></li></ul><ReportContent v-if="analysis?.answer" :tokens="citationReport.tokens" /><div v-else class="analysis-failure"><AppIcon name="info" :size="22" /><h4>分析未全部完成</h4><p>{{ analysis?.message || result.message }}</p></div><details v-if="analysis?.inputCoverage?.length" class="coverage-details"><summary>模型输入覆盖情况</summary><p>模型接收精简字段、全量统计及代表记录；全量统计仅覆盖已采集数据，不代表逐条阅读全部原文。</p><ul><li v-for="(item, index) in analysis.inputCoverage" :key="`${index}:${item.source}`">{{ sourceNames[item.source] || item.source }}：已采集 {{ item.collectedRecords }} 条；统计覆盖 {{ item.summarizedRecords ?? item.providedRecords }} 条；代表记录 {{ item.providedRecords }} 条{{ item.limited ? '（记录或字段受限）' : '' }}<details v-if="item.statistics"><summary>查看全量统计</summary><pre>{{ JSON.stringify(item.statistics, null, 2) }}</pre></details></li></ul></details><details v-if="citationReport.references.length" class="report-references"><summary>参考来源（{{ citationReport.references.length }}）</summary><ol class="report-reference-list"><li v-for="reference in citationReport.references" :key="reference.id"><strong>[{{ reference.number }}] {{ reference.label }}</strong><a v-for="link in reference.urls" :key="link" :href="link" target="_blank" rel="noopener noreferrer">{{ link }}</a><small>{{ reference.note }}{{ reference.url ? '' : ' 暂无可追溯链接。' }}</small></li></ol></details><div class="report-footer"><AppIcon name="shield" :size="16" />仅接入第1、2、3步，不代表七步全流程报告。</div></article><aside class="run-summary" aria-label="本次执行概览"><h3>执行概览</h3><dl><div><dt>完成步骤</dt><dd>{{ completedSteps }} / 7</dd></div><div><dt>总耗时</dt><dd>{{ duration }}</dd></div><div><dt>完整采集来源</dt><dd>{{ successSources }} / {{ sources.length }}</dd></div><div><dt>有缺口的来源</dt><dd>{{ sourceGaps }}</dd></div><div><dt>模型状态</dt><dd>{{ analysis?.status === 'COMPLETED' ? '分析完成' : analysis?.status === 'TIMED_OUT' ? '分析超时' : analysis ? '分析失败' : '未执行' }}</dd></div></dl><div v-if="result.identity" class="identity-summary"><h4>已核验身份</h4><p>{{ result.identity.symbol }}</p><span>{{ result.identity.organism }} · {{ result.identity.taxonId }}</span><code>{{ result.identity.uniprotAccession }}</code><code>{{ result.identity.ensemblGeneId }}</code></div><div class="request-id"><span>请求 ID</span><code>{{ result.requestId }}</code></div><p v-if="sourceGaps" class="gap-note">部分来源未完整采集。请在数据来源中查看具体原因。</p></aside></div>
          </section>
          <section v-else-if="activeTab === 'sources'" id="panel-sources" role="tabpanel" aria-labelledby="tab-sources"><div class="sources-heading"><div><h3>官方来源与采集记录</h3><p>区分成功、无命中、失败和未配置；无命中不等于没有科学证据。</p></div><label class="source-search"><AppIcon name="search" :size="17" /><input v-model="sourceQuery" placeholder="搜索数据来源" aria-label="搜索数据来源" /></label></div><div v-if="!sources.length" class="empty-state compact"><AppIcon name="book" :size="30" /><h3>暂无采集记录</h3><p>{{ busy ? '调研任务仍在执行，结束后将显示各来源结果。' : '开始生成后可查看来源、记录和查询审计。' }}</p></div><p v-else-if="!filteredSources.length" class="no-matches">没有匹配的数据来源。</p><details v-for="source in filteredSources" :key="source.source" class="source-details"><summary><strong>{{ sourceNames[source.source] || source.source }}</strong><span :class="['source-status', source.status]">{{ sourceStatuses[source.status] || source.status }}</span><span class="source-count">{{ source.records.length }} / {{ source.total < 0 ? '未知' : source.total }} 条 · {{ source.complete ? '采集完整' : '采集未完整' }}</span><AppIcon name="chevron" :size="16" /></summary><ul v-if="source.limitations?.length" class="source-limitations"><li v-for="note in source.limitations" :key="note">{{ note }}</li></ul><h4>来源字段与查询口径</h4><pre>{{ JSON.stringify(source.metadata, null, 2) }}</pre><h4>记录预览 · 最多 3 条</h4><p class="preview-note">引用格式：{{ source.source }}:序号；下载完整数据可查看全部已采集记录。</p><pre>{{ JSON.stringify(source.records.slice(0, 3), null, 2) }}</pre><h4>查询审计</h4><pre>{{ JSON.stringify(source.requests, null, 2) }}</pre></details><ul v-if="result?.limitations?.length" class="source-limitations overall-limitations"><li v-for="note in result.limitations" :key="note">{{ note }}</li></ul></section>
          <section v-else id="panel-logs" role="tabpanel" aria-labelledby="tab-logs"><div class="sources-heading"><div><h3>本次执行记录</h3><p>记录请求开始、执行结束及失败说明。</p></div><span class="log-count">{{ logs.length }} 条记录</span></div><div v-if="!logs.length" class="empty-state compact"><AppIcon name="activity" :size="30" /><h3>还没有执行记录</h3><p>点击“开始生成”，即可查看本次执行记录。</p></div><ol v-else class="log-list"><li v-for="(log, index) in logs" :key="index"><span class="log-icon"><AppIcon :name="busy && index === logs.length - 1 ? 'clock' : status === 'failed' && index === logs.length - 1 ? 'info' : 'check'" :size="16" /></span><div><div class="log-heading"><h4>{{ log.title }}</h4><time>{{ log.time }}</time></div><p>{{ log.detail }}</p></div></li></ol></section>
        </section>
        <footer class="page-footer"><span>TargetSearch / 让研发判断有据可循</span><span>官方数据 · 来源可追溯 · AI 初稿需复核</span></footer>
      </div>
    </main>
  </div>
</template>
