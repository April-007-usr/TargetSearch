<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import AppIcon from './components/AppIcon.vue'
import { researchSteps } from './data/demo'
import { useResearch } from './composables/useResearch'
import { isMockMode, reportToMarkdown } from './services/research'

const { target, report, receipt, status, progress, currentStep, currentMessage, error, logs, busy, lastCompletedAt, taskId, executionMode, generate, cancel } = useResearch()
const activeTab = ref('report')
const activeChapter = ref('overview')
const sourceQuery = ref('')
const sourceDialog = ref(null)
const selectedSource = ref(null)
const toast = ref('')
const editingNotes = ref(false)
let toastTimer
const tabs = [{ id: 'report', label: '调研报告', icon: 'file' }, { id: 'sources', label: '证据与来源', icon: 'book' }, { id: 'process', label: '生成记录', icon: 'activity' }]
const filteredSources = computed(() => (report.value?.sources || []).filter((source) => `${source.id} ${source.name} ${source.description}`.toLowerCase().includes(sourceQuery.value.toLowerCase())))
const isDemo = computed(() => executionMode.value === 'mock')
const sourceLabel = (id) => {
  const index = report.value?.sources.findIndex((source) => source.id === id) ?? -1
  return index < 0 ? '[待核验]' : `[${index + 1}]`
}
const statusLabel = computed(() => ({ idle: '等待生成', running: '正在调研', received: '请求已接收', completed: isDemo.value ? '演示完成' : '生成完成', failed: '生成失败' })[status.value])
const safeLink = (url) => {
  try { const link = new URL(url); return ['https:', 'http:'].includes(link.protocol) ? link.href : null } catch { return null }
}

async function navigate(id) {
  activeTab.value = 'report'
  activeChapter.value = id
  await nextTick()
  document.getElementById(id)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

function openSource(id) {
  selectedSource.value = report.value?.sources.find((source) => source.id === id)
  if (!selectedSource.value) return notify('尚未提供该来源的详情。')
  sourceDialog.value.showModal()
}

function notify(message) {
  toast.value = message
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => { toast.value = '' }, 3200)
}

function exportReport() {
  if (!report.value) return
  const text = reportToMarkdown(report.value)
  const objectUrl = URL.createObjectURL(new Blob([text], { type: 'text/markdown;charset=utf-8' }))
  const anchor = document.createElement('a')
  anchor.href = objectUrl
  anchor.download = `${report.value.target.replace(/[^\p{L}\p{N}_-]/gu, '_')}-靶点身份与可药性报告.md`
  anchor.click()
  setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
  notify('报告已导出，包含来源与人工备注。')
}

async function printReport() {
  activeTab.value = 'report'
  await nextTick()
  window.print()
}

function loadExample() {
  if (busy.value) return
  target.value = 'MRGPRX2'
  document.getElementById('target-input')?.focus()
}

watch(status, (value) => { if (value === 'completed') activeTab.value = 'report' })
</script>

<template>
  <div class="app-shell">
    <aside class="sidebar" aria-label="工作台导航">
      <a class="brand" href="#" @click.prevent="navigate('overview')">
        <span class="brand-mark"><AppIcon name="target" :size="25" /></span>
        <span>Target<span class="brand-light">Search</span><small>靶点身份与可药性助手</small></span>
      </a>
      <div class="workspace-label">WORKSPACE <span>研发工作空间</span></div>
      <nav class="main-nav">
        <button v-for="tab in tabs" :key="tab.id" :class="['nav-item', { active: activeTab === tab.id }]" @click="activeTab = tab.id">
          <AppIcon :name="tab.id === 'report' ? 'grid' : tab.icon" :size="19" />{{ tab.id === 'report' ? '调研工作台' : tab.label }}
          <span v-if="tab.id === 'sources'" class="nav-count">{{ report?.sources.length || 0 }}</span>
        </button>
      </nav>
      <div class="sidebar-divider"></div>
      <div class="section-label">报告目录 <span>CONTENTS</span></div>
      <nav v-if="report" class="chapter-nav" aria-label="报告章节">
        <button :class="{ selected: activeChapter === 'overview' && activeTab === 'report' }" @click="navigate('overview')"><span class="chapter-dot"></span>调研摘要</button>
        <button v-for="chapter in report.chapters" :key="chapter.id" :class="{ selected: activeChapter === chapter.id && activeTab === 'report' }" @click="navigate(chapter.id)"><span class="chapter-dot"></span>{{ chapter.title }}</button>
        <button :class="{ selected: activeChapter === 'appendix' && activeTab === 'report' }" @click="navigate('appendix')"><span class="chapter-dot"></span>来源与人工核验</button>
      </nav>
      <p v-else class="sidebar-empty">生成报告后显示章节目录。</p>
      <div class="sidebar-bottom">
        <div class="evidence-note"><AppIcon name="shield" :size="19" /><strong>让每个判断都有据可循</strong><p>关键结论关联来源，<br />不确定的信息明确标注。</p></div>
        <div class="workspace-user"><span class="avatar">研</span><span>研发评估工作空间<small>TargetSearch · v0.1</small></span></div>
      </div>
    </aside>

    <main class="main-content">
      <header class="topbar">
        <div class="breadcrumb">工作空间 <AppIcon name="chevron" :size="13" /><span>{{ tabs.find(tab => tab.id === activeTab)?.label }}</span></div>
        <div class="topbar-right"><span :class="['mode-pill', { live: !isMockMode }]"><span></span>{{ isMockMode ? '前端模拟模式' : (isDemo ? '后端演示模式' : '后端连接模式') }}</span><span class="top-avatar" aria-label="研发工作空间">研</span></div>
      </header>

      <div class="page-content">
        <section class="page-heading">
          <div><div class="eyebrow">TARGET RESEARCH WORKSPACE</div><h1>从一个靶点，开始一次探索<span>。</span></h1><p>核验靶点身份，归集可药性与人遗传学证据。</p></div>
          <span class="heading-tag"><AppIcon name="flask" :size="17" /> 身份与可药性调研</span>
        </section>

        <section class="input-card" aria-labelledby="research-title">
          <div class="input-heading"><h2 id="research-title"><AppIcon name="search" :size="19" />开启靶点调研</h2><span>第一步 · 身份与可药性 · 来源可追溯</span></div>
          <form class="research-form" @submit.prevent="generate">
            <div class="target-field"><label for="target-input">靶点名称 <span aria-hidden="true">*</span></label><div class="target-input-wrap"><AppIcon name="target" :size="20" /><input id="target-input" v-model="target" :disabled="busy" required maxlength="80" autocomplete="off" placeholder="输入标准基因名，如 MRGPRX2" :aria-describedby="error ? 'generation-error' : 'target-help'" /></div></div>
            <button type="submit" class="button button-primary generate-button" :disabled="busy"><AppIcon :name="busy ? 'refresh' : 'spark'" :class="{ spinning: busy }" :size="18" />{{ busy ? '正在生成…' : '开始生成' }}</button>
            <button type="button" class="button button-secondary" :disabled="busy || !report" @click="generate"><AppIcon name="refresh" :size="17" />重新生成</button>
          </form>
          <div id="target-help" class="input-footnote"><span>试试看 <button class="example-button" :disabled="busy" @click="loadExample">MRGPRX2</button></span><span><AppIcon name="info" :size="14" />{{ isMockMode ? '当前为前端模拟流程，未调用大模型或实时数据。' : (isDemo ? '当前为后端演示流程，未调用大模型或实时数据。' : '报告由后端生成，请人工核验关键结论。') }}</span></div>
          <div v-if="error" id="generation-error" class="error-message" role="alert"><AppIcon name="info" :size="17" />{{ error }}</div>
        </section>

        <section v-if="receipt" class="receipt-card" role="status" aria-labelledby="receipt-title">
          <h2 id="receipt-title"><AppIcon name="check" :size="20" />DeepSeek 回答</h2>
          <dl class="receipt-details">
            <div><dt>接收靶点</dt><dd>{{ receipt.target }}</dd></div>
            <div><dt>返回状态</dt><dd>{{ receipt.status }}（已完成）</dd></div>
            <div><dt>请求 ID</dt><dd><code>{{ receipt.requestId }}</code></dd></div>
            <div><dt>耗时</dt><dd>{{ receipt.elapsedMs }} ms</dd></div>
          </dl>
          <p>{{ receipt.message }}</p>
          <p class="agent-answer">{{ receipt.answer }}</p>
          <p>本次仅调用模型，未查询实时数据源；关键内容需人工核验。</p>
        </section>

        <section class="workflow" aria-label="调研进度" aria-live="polite" :aria-busy="busy">
          <div class="workflow-meta"><span :class="['workflow-status', status]"><span class="status-dot"></span>{{ statusLabel }}<span class="progress-message">{{ status === 'received' ? '前后端请求已连通' : busy ? currentMessage : (lastCompletedAt ? `${lastCompletedAt} 更新` : '输入靶点后即可开始') }}</span></span><button v-if="busy" class="text-button" @click="cancel">停止等待</button><span v-else class="workflow-hint">{{ isDemo ? '演示流程 · 不代表真实采集进度' : '任务执行 · 进度记录 · 报告生成' }}</span></div>
          <div v-if="taskId && !receipt" class="task-id-line">任务 ID <code>{{ taskId }}</code></div>
          <div class="step-track"><div v-for="(step, index) in researchSteps" :key="step.title" :class="['step', { current: busy && currentStep === index, done: currentStep > index, failed: status === 'failed' && currentStep === index }]"><span class="step-number"><AppIcon v-if="currentStep > index" name="check" :size="15" /><span v-else>{{ index + 1 }}</span></span><span class="step-text"><strong>{{ step.title }}</strong><small>{{ step.detail }}</small></span><div v-if="index !== researchSteps.length - 1" class="step-line"></div></div></div>
          <div v-if="busy" class="progress-track" role="progressbar" :aria-valuenow="progress" aria-valuemin="0" aria-valuemax="100" aria-label="调研进度"><span :style="{ width: `${progress}%` }"></span></div>
        </section>

        <div class="results-toolbar"><div class="tabs" role="tablist" aria-label="结果视图"><button v-for="tab in tabs" :id="`tab-${tab.id}`" :key="tab.id" role="tab" :aria-selected="activeTab === tab.id" :aria-controls="`panel-${tab.id}`" :class="{ active: activeTab === tab.id }" @click="activeTab = tab.id"><AppIcon :name="tab.icon" :size="17" />{{ tab.label }}<span v-if="tab.id === 'sources'" class="tab-count">{{ report?.sources.length || 0 }}</span></button></div><div class="result-actions"><button class="button button-small" :disabled="!report || busy" @click="printReport"><AppIcon name="print" :size="16" /><span>打印</span></button><button class="button button-small" :disabled="!report || busy" @click="exportReport"><AppIcon name="download" :size="16" />导出报告</button></div></div>

        <div v-if="busy || (error && report)" class="result-notice" role="status">{{ busy ? '正在处理新任务，下方仍展示上一份结果或初始示例。' : '本次生成未成功，下方保留上一份结果或初始示例。' }}</div>

        <section v-if="activeTab === 'report'" id="panel-report" class="report-panel" role="tabpanel" aria-labelledby="tab-report">
          <template v-if="report">
            <article id="overview" class="overview-card">
              <div class="report-title-row"><div><div class="eyebrow">TARGET OVERVIEW</div><h2>{{ report.target }} <span>靶点身份与可药性报告</span></h2><div class="report-metadata"><span>报告初稿</span><span>靶点身份与可药性</span><span>{{ report.mode === 'mock' ? '演示报告 · 未核验' : '待人工复核' }}</span></div></div><span class="outline-tag"><AppIcon name="file" :size="14" />{{ report.mode === 'mock' ? '示例预览' : 'AI 初稿' }}</span></div>
              <div class="summary-callout"><span class="summary-icon"><AppIcon name="spark" :size="19" /></span><div><strong>{{ report.mode === 'mock' ? '先看框架，再形成判断' : '第一步调研摘要' }}</strong><p>{{ report.summary }}</p></div></div>
            </article>

            <div class="chapter-grid">
              <article v-for="chapter in report.chapters" :id="chapter.id" :key="chapter.id" class="chapter-card full-width">
                <div class="chapter-heading"><div><span class="chapter-label">{{ chapter.label }}</span><h3>{{ chapter.title }}</h3></div><span class="evidence-tag">{{ chapter.tag || '待核验' }}</span></div>
                <div v-if="chapter.sections?.length" class="chapter-narrative">
                  <section v-for="section in chapter.sections" :key="section.id" class="narrative-section">
                    <h4>{{ section.title }}</h4>
                    <p v-for="(paragraph, index) in section.paragraphs" :key="index"><span v-if="paragraph.kind !== 'FACT'" class="paragraph-kind">{{ paragraph.kind === 'INFERENCE' ? '推断' : '证据局限' }}</span>{{ paragraph.text }}<span class="paragraph-references"><button v-for="id in paragraph.sourceIds" :key="id" class="source-ref" :aria-label="`查看来源${sourceLabel(id)}`" @click="openSource(id)">{{ sourceLabel(id) }}</button></span></p>
                  </section>
                </div>
                <ul v-else class="chapter-bullets"><li v-for="bullet in chapter.bullets" :key="bullet">{{ bullet }}</li></ul>
                <section v-if="chapter.keyLimitations?.length" class="key-limitations"><h4>主要局限</h4><ul><li v-for="item in chapter.keyLimitations" :key="item">{{ item }}</li></ul></section>
                <details v-if="chapter.collectionNotes?.length" class="collection-notes"><summary>查看完整采集记录与缺口（{{ chapter.collectionNotes.length }}条）</summary><ul><li v-for="item in chapter.collectionNotes" :key="item">{{ item }}</li></ul></details>
                <div class="chapter-footer"><span>{{ report.mode === 'mock' ? '示例框架 · 非事实结论' : '请结合证据与原始来源核验' }}</span><div v-if="chapter.sourceIds.length" class="chapter-sources"><span>{{ report.mode === 'mock' ? '待查询入口' : '来源' }}</span><button v-for="sourceId in chapter.sourceIds" :key="sourceId" class="source-ref" @click="openSource(sourceId)">{{ sourceLabel(sourceId) }}</button></div></div>
              </article>
            </div>

            <article id="appendix" class="appendix-card"><div class="chapter-heading"><div><span class="chapter-label">附录</span><h3>信息来源与人工核验</h3></div><AppIcon name="shield" :size="20" /></div><p class="appendix-intro">{{ report.mode === 'mock' ? '来源卡片当前仅为数据库入口，尚未提供支持结论的原始记录。' : '来源详情与关键结论核验记录。' }}</p><div class="verification-grid"><div v-for="item in report.verifications" :key="item.item"><strong>{{ item.item }}</strong><p>{{ item.result }}</p></div></div><div class="notes-heading"><h4>AI 生成与人工修改说明</h4><button class="text-button" @click="editingNotes = !editingNotes"><AppIcon :name="editingNotes ? 'check' : 'edit'" :size="14" />{{ editingNotes ? '完成编辑' : '添加备注' }}</button></div><p class="ai-disclosure">{{ report.mode === 'mock' ? '当前报告由预设模板填充，未调用 AI；“生成记录”展示预设提示词和模拟步骤。' : '报告由后端调研流程生成，请结合生成记录与原始证据核验。' }}</p><textarea v-if="editingNotes" v-model="report.humanNotes" class="notes-input" rows="3" aria-label="人工修改说明" placeholder="记录人工核验内容、修改原因和仍待确认的问题；备注仅保留在当前页面，导出后可保存。"></textarea><p v-else-if="report.humanNotes" class="human-notes">{{ report.humanNotes }}</p><p v-else class="muted">暂无人工修改记录。备注仅保留在当前页面，可随报告导出。</p></article>
          </template>
          <div v-else-if="!receipt" class="empty-state"><span class="empty-icon"><AppIcon name="file" :size="32" /></span><h2>你的下一份调研，从这里开始</h2><p>输入靶点名称，生成报告后在此查看第一步结果与证据来源。</p><button class="button button-secondary" @click="loadExample">使用 MRGPRX2 示例</button></div>
        </section>

        <section v-else-if="activeTab === 'sources'" id="panel-sources" class="sources-panel" role="tabpanel" aria-labelledby="tab-sources"><div class="panel-heading"><div><h2>证据与来源</h2><p>{{ isDemo ? '以下为待接入的查询入口，未检索原始记录，也未核验报告结论。' : '查看证据内容、原始链接和核验状态。' }}</p></div><label class="source-search"><AppIcon name="search" :size="17" /><input v-model="sourceQuery" placeholder="搜索来源" aria-label="搜索来源" /></label></div><div v-if="filteredSources.length" class="sources-grid"><button v-for="source in filteredSources" :key="source.id" class="source-card" @click="openSource(source.id)"><span class="source-card-top"><span class="source-symbol"><AppIcon name="book" :size="20" /></span><span class="source-id">{{ sourceLabel(source.id) }}</span></span><strong>{{ source.name }}</strong><span class="source-kind">{{ source.kind || '原始来源' }}</span><p>{{ source.description }}</p><span class="source-card-footer"><span>{{ source.status || '待核验' }}</span><AppIcon name="chevron" :size="16" /></span></button></div><div v-else class="empty-state compact"><AppIcon name="search" :size="30" /><h3>暂无匹配来源</h3><p>试试其他关键词，或先生成一份报告。</p></div><div class="confidence-guide"><AppIcon name="info" :size="19" /><p><strong>标注口径：</strong>监管、文献、公司表示来源类型；单源表示仅有一个来源；推断表示分析判断。来源类型与证据强弱需分别评估。</p></div></section>

        <section v-else id="panel-process" class="process-panel" role="tabpanel" aria-labelledby="tab-process"><div class="panel-heading"><div><h2>生成记录</h2><p>{{ isDemo ? '记录演示步骤；后端演示未调用模型，不产生实际提问。' : '查看本次调研的执行步骤与后端提供的提示词记录。' }}</p></div><span class="outline-tag">{{ logs.length }} 条记录</span></div><div v-if="!logs.length" class="empty-state compact"><AppIcon name="activity" :size="32" /><h3>还没有生成记录</h3><p>点击“开始生成”，在这里查看每一步的处理过程。</p></div><ol v-else class="log-list"><li v-for="(log, index) in logs" :key="index"><span class="log-dot"><AppIcon :name="log.status === 'FAILED' ? 'info' : (log.status === 'RUNNING' || (busy && index === logs.length - 1) ? 'clock' : 'check')" :size="14" /></span><div><div class="log-heading"><strong>{{ log.title }}</strong><span v-if="log.simulated" class="evidence-tag">演示步骤</span><time>{{ log.time }}</time></div><p>{{ log.detail }}</p></div></li></ol></section>

        <footer class="page-footer"><span><AppIcon name="target" :size="15" />TargetSearch <span class="footer-divider">/</span>让研发决策更有依据</span><span>{{ isDemo ? '演示报告 · 数据与结论均待核验' : 'AI 辅助调研 · 关键结论需人工复核' }}</span></footer>
      </div>
    </main>

    <dialog ref="sourceDialog" class="source-dialog" aria-labelledby="source-dialog-title" @click="(event) => { if (event.target === sourceDialog) sourceDialog.close() }">
      <template v-if="selectedSource"><div class="dialog-heading"><span class="eyebrow">SOURCE DETAILS · {{ sourceLabel(selectedSource.id) }}</span><button class="icon-button" aria-label="关闭来源详情" @click="sourceDialog.close()"><AppIcon name="close" /></button></div><h2 id="source-dialog-title">{{ selectedSource.name }}</h2><span class="evidence-tag">{{ selectedSource.kind || '原始来源' }}</span><p>{{ selectedSource.description }}</p><div class="source-detail-note"><strong>核验状态：{{ selectedSource.status || '待核验' }}</strong><p>{{ report?.mode === 'mock' ? '这是数据库入口示例，不是支持报告结论的文献或试验记录。当前尚未执行 API 查询。' : (selectedSource.excerpt || '未提供证据摘录，请查看原始链接并人工核验。') }}</p></div><p v-if="selectedSource.retrievedAt" class="muted">检索时间：{{ selectedSource.retrievedAt }}</p><a v-if="safeLink(selectedSource.url)" class="button button-primary" :href="safeLink(selectedSource.url)" target="_blank" rel="noopener noreferrer">{{ report?.mode === 'mock' ? '打开查询入口' : '查看原始来源' }}<AppIcon name="external" :size="16" /></a><p v-else class="muted">尚未提供有效的 HTTP/HTTPS 来源链接。</p></template>
    </dialog>
    <Transition name="toast"><div v-if="toast" class="toast-message" role="status"><AppIcon name="check" :size="17" />{{ toast }}</div></Transition>
  </div>
</template>
