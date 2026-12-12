import { sourceNames, sourceStatuses } from '../data/workflow.js'

const evidenceId = '[A-Za-z][A-Za-z0-9-]*:[A-Za-z0-9_-]+'
const citationPattern = () => new RegExp(`\\[(${evidenceId}(?:\\s*[,，;；、]\\s*${evidenceId})*)\\]`, 'g')

// 链接只用于导航，不执行模型返回的HTML或脚本，也不暴露带凭据的URL。
function safeUrl(value) {
  if (typeof value !== 'string' || !value.trim()) return null
  try {
    const url = new URL(value)
    if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) return null
    const sensitive = new Set(['apikey', 'api_key', 'key', 'token', 'access_token', 'password', 'authorization'])
    if ([...url.searchParams.keys()].some(key => sensitive.has(key.toLowerCase()))) return null
    return url.href
  } catch { return null }
}

function uniqueUrls(values) { return [...new Set(values.map(safeUrl).filter(Boolean))] }

function identityUrls(identity) {
  if (!identity) return []
  return uniqueUrls([
    /^HGNC:\d+$/.test(identity.hgncId || '') ? `https://www.genenames.org/data/gene-symbol-report/#!/hgnc_id/${identity.hgncId}` : null,
    /^[A-Z0-9]+$/.test(identity.uniprotAccession || '') ? `https://www.uniprot.org/uniprotkb/${identity.uniprotAccession}/entry` : null,
  ])
}

function targetUrl(identity) {
  return /^ENSG\d+$/.test(identity?.ensemblGeneId || '') ? `https://platform.opentargets.org/target/${identity.ensemblGeneId}` : null
}

function pdbId(value) {
  if (typeof value !== 'string' || !/^(?:[1-9][a-z0-9]{3}|pdb_[a-z0-9]{8})$/i.test(value)) return null
  const id = value.toLowerCase()
  return /^pdb_0000[1-9][a-z0-9]{3}$/.test(id) ? id.slice(8) : id
}

function recordUrl(source, record, identity) {
  switch (source) {
    case 'pubmed':
    case 'pubmed-search': return /^[1-9]\d{0,11}$/.test(record.pmid || '') ? `https://pubmed.ncbi.nlm.nih.gov/${record.pmid}/` : null
    case 'rcsb': return pdbId(record.identifier) ? `https://www.rcsb.org/structure/${pdbId(record.identifier)}` : null
    case 'pdbe': return pdbId(record.pdbId) ? `https://www.ebi.ac.uk/pdbe/entry/pdb/${pdbId(record.pdbId)}` : null
    case 'hgnc': return /^HGNC:\d+$/.test(record.hgnc_id || '') ? `https://www.genenames.org/data/gene-symbol-report/#!/hgnc_id/${record.hgnc_id}` : null
    case 'uniprot': return /^[A-Z0-9]+$/.test(record.primaryAccession || '') ? `https://www.uniprot.org/uniprotkb/${record.primaryAccession}/entry` : null
    case 'ensembl': return /^ENSG\d+$/.test(record.id || '') ? `https://www.ensembl.org/Homo_sapiens/Gene/Summary?g=${record.id}` : null
    case 'interpro': return /^IPR\d+$/.test(record.metadata?.accession || '') ? `https://www.ebi.ac.uk/interpro/entry/InterPro/${record.metadata.accession}/` : null
    case 'clinvar': return /^\d+$/.test(String(record.uid || '')) ? `https://www.ncbi.nlm.nih.gov/clinvar/variation/${record.uid}/` : null
    case 'omim': {
      const id = record.entry?.mimNumber ?? record.mimNumber
      return /^\d{6}$/.test(String(id || '')) ? `https://omim.org/entry/${id}` : null
    }
    case 'open-targets':
    case 'open-targets-genetics': return targetUrl(identity)
    default: return null
  }
}

function queryUrls(source, identity) {
  // GraphQL是POST查询，直接打开接口URL无法还原请求，改为对应的靶点入口。
  if (source.source.startsWith('open-targets') && source.requests?.length) return uniqueUrls([targetUrl(identity)])
  return uniqueUrls((source.requests || []).filter(request => request.method === 'GET').map(request => request.url)).slice(0, 1)
}

function resolveCitation(id, result) {
  if (id === 'identity:verified') {
    return { label: '靶点身份交叉核验', note: 'HGNC 与 UniProt 的身份核验依据。', urls: identityUrls(result.identity) }
  }
  if (id === 'methods:interpretation') {
    const guide = result.analysis?.interpretationGuide || {}
    return { label: '证据解释方法', note: '方法定义，不作为本靶点的新事实证据。', urls: uniqueUrls(
      Object.values(guide).flatMap(value => value && typeof value === 'object' ? [value.source, value.referenceSource] : [])) }
  }
  const [sourceId, suffix] = id.split(':')
  const source = result.sources?.find(item => item.source === sourceId)
  const name = sourceNames[sourceId] || sourceId
  if (!source) return { label: `${name} · 证据缺失`, note: '当前结果中未找到对应来源，无法关联链接。', urls: [] }
  if (/^[1-9]\d*$/.test(suffix)) {
    const index = Number(suffix) - 1
    const record = Number.isSafeInteger(index) ? source.records?.[index] : null
    if (!record || typeof record !== 'object') return { label: `${name} · 记录缺失`, note: '当前结果中未找到对应原始记录，无法关联链接。', urls: [] }
    if (['structure-tools', 'biology-tools'].includes(sourceId)) {
      const nested = sourceId === 'biology-tools' ? (record.result?.records || []).flatMap(row => [row._links?.self?.href, recordUrl('pubmed', row), ...(row.sourceUrls || [])]) : []
      const direct = uniqueUrls([record._links?.self?.href, ...nested])
      const audits = uniqueUrls((record.result?.requests || []).filter(request => request.method === 'GET').map(request => request.url))
      return { label: `${name} · 调用 ${suffix}`, note: `工具：${record.toolName || '未知'}；状态：${record.status || '未知'}。${record.cached ? '复用本次已采集结果。' : ''}失败或省略的数据仅支持状态与缺口说明。`,
        urls: (direct.length ? direct : audits).slice(0, sourceId === 'biology-tools' ? 10 : 1) }
    }
    const direct = uniqueUrls([recordUrl(sourceId, record, result.identity), record._links?.self?.href])
    if (['rcsb', 'pdbe'].includes(sourceId) && !direct.length) {
      return { label: `${name} · 记录 ${suffix}`, note: '当前结构记录缺少有效PDB编号，无法关联条目链接。', urls: [] }
    }
    return { label: `${name} · 记录 ${suffix}`, note: direct.length ? '对应数据库条目或来源入口；完整记录见下载的采集数据。' : '链接指向本次来源查询；完整记录见下载的采集数据。',
      urls: direct.length ? direct.slice(0, 1) : queryUrls(source, result.identity) }
  }
  const labels = { status: '采集状态', summary: '已采集记录统计', metadata: '来源元数据' }
  const notes = { status: `本次状态：${sourceStatuses[source.status] || source.status}；仅支持采集状态说明。`, summary: '由程序汇总已采集记录，不是单条研究或论文。', metadata: '来自本次来源返回的元数据。' }
  if (!labels[suffix]) return { label: `${name} · 证据缺失`, note: '无法识别该证据编号。', urls: [] }
  return { label: `${name} · ${labels[suffix]}`, note: notes[suffix], urls: queryUrls(source, result.identity) }
}

/** 数字编号只作用于显示和Markdown导出，原始JSON中的证据编号保持原样。 */
export function createCitationReport(result) {
  const answer = result?.analysis?.answer || ''
  const tokens = [], references = [], byId = new Map()
  let cursor = 0
  for (const match of answer.matchAll(citationPattern())) {
    if (match.index > cursor) tokens.push({ type: 'text', text: answer.slice(cursor, match.index) })
    for (const id of match[1].split(/\s*[,，;；、]\s*/)) {
      if (!byId.has(id)) {
        const reference = { id, number: references.length + 1, ...resolveCitation(id, result) }
        reference.url = reference.urls[0] || null
        reference.title = [reference.label, reference.note, ...reference.urls, !reference.url ? '暂无可追溯链接。' : null].filter(Boolean).join('\n')
        references.push(reference); byId.set(id, reference)
      }
      tokens.push({ type: 'citation', reference: byId.get(id) })
    }
    cursor = match.index + match[0].length
  }
  if (cursor < answer.length) tokens.push({ type: 'text', text: answer.slice(cursor) })
  const text = tokens.map(token => token.type === 'text' ? token.text : `[${token.reference.number}]`).join('')
  const bibliography = references.map(reference => `[${reference.number}] ${reference.label}\n${reference.urls.map(url => `- <${url}>`).join('\n') || '暂无可追溯链接。'}\n${reference.note}`).join('\n\n')
  return { tokens, references, text, markdown: text + (bibliography ? `\n\n## 参考来源\n\n${bibliography}` : '') }
}
