import test from 'node:test'
import assert from 'node:assert/strict'
import { createCitationReport } from '../src/services/citations.js'
import { createReportBlocks } from '../src/services/reportBlocks.js'

const plain = tokens => tokens.map(token => token.type === 'text' ? token.text : `[${token.reference.number}]`).join('')
const parse = answer => createReportBlocks([{ type: 'text', text: answer }])

test('renders the six-column structure inventory and preserves each row citation and source link', () => {
  const ids = ['7S8L', '7S8M', '7S8N', '7S8O', '7VDH', '7VDL', '7VDM', '7VUY', '7VUZ', '7VV0', '7VV3', '7VV4', '7VV5', '7VV6', '9WVX', '9ZJD']
  const answer = '3.1 实验结构检索与清单\n\n'
    + 'PDB编号与证据 | 实验方法 | 分辨率（原始值，Å） | 非聚合物配体 | 论文DOI | 详情状态\n'
    + '--- | --- | --- | --- | --- | ---\n'
    + ids.map((id, i) => `${id}[rcsb:${i + 1}][pdbe:${i + 1}] | Electron Microscopy | 2.45 | CLR；6IB | 10.1038/example | SUCCESS`).join('\n')
    + '\n\n清单仅覆盖已采集条目。[rcsb:1]'
  const result = { analysis: { answer }, sources: [
    { source: 'rcsb', records: ids.map(identifier => ({ identifier })) },
    { source: 'pdbe', records: ids.map(pdbId => ({ pdbId })) },
  ] }
  const before = JSON.stringify(result)
  const report = createCitationReport(result)
  const originalTokens = JSON.stringify(report.tokens)
  const blocks = createReportBlocks(report.tokens)
  assert.deepEqual(blocks.map(block => block.type), ['text', 'table', 'text'])
  const table = blocks[1]
  assert.equal(table.headers.length, 6)
  assert.equal(table.rows.length, 16)
  for (let i = 0; i < ids.length; i++) {
    assert.equal(table.rows[i].length, 6)
    const [id, rcsb, pdbe] = table.rows[i][0]
    assert.equal(id.text, ids[i])
    assert.equal(rcsb.reference.number, 2 * i + 1)
    assert.equal(pdbe.reference.number, 2 * i + 2)
    assert.equal(rcsb.reference.url, `https://www.rcsb.org/structure/${ids[i].toLowerCase()}`)
    assert.equal(pdbe.reference.url, `https://www.ebi.ac.uk/pdbe/entry/pdb/${ids[i].toLowerCase()}`)
  }
  assert.match(plain(blocks[2].tokens), /清单仅覆盖已采集条目。\[1\]/)
  assert.equal(JSON.stringify(result), before)
  assert.equal(JSON.stringify(report.tokens), originalTokens)
  assert.ok(report.markdown.includes('--- | ---'))
})

test('accepts outer borders, CRLF, alignment, escaped pipes and pipes in code spans', () => {
  const [table] = parse('| 名称 | 值 | 说明 |\r\n| :--- | ---: | :---: |\r\n| A\\|B | 2.45 | `a|b` |\r\n| C | | ``a|`b`` |')
  assert.equal(table.type, 'table')
  assert.deepEqual(table.alignments, ['left', 'right', 'center'])
  assert.deepEqual(table.rows.map(row => row.map(plain)), [['A|B', '2.45', '`a|b`'], ['C', '', '``a|`b``']])
})

test('preserves ordinary prose, invalid table headers and fenced examples as text', () => {
  for (const answer of ['说明 A | B\n下一行', 'A | B\n--- | invalid\n1 | 2', '```text\nA | B\n--- | ---\n1 | 2\n```', '~~~\nA | B\n--- | ---\n1 | 2\n~~~']) {
    const blocks = parse(answer)
    assert.equal(blocks.length, 1)
    assert.equal(blocks[0].type, 'text')
    assert.equal(plain(blocks[0].tokens), answer)
  }
})

test('keeps text between multiple tables and does not discard malformed rows', () => {
  const blocks = parse('A | B\n--- | ---\n1 | 2\n3 | 4 | 5\n\n第二张表\n\nC | D\n--- | ---\nx | y\n结尾')
  assert.deepEqual(blocks.map(block => block.type), ['table', 'text', 'table', 'text'])
  assert.match(plain(blocks[1].tokens), /3 \| 4 \| 5/)
  assert.equal(plain(blocks[3].tokens), '结尾')
})

test('renders actual table elements and escapes HTML while retaining citation hover links', async () => {
  const { createServer } = await import('vite')
  const { createSSRApp } = await import('vue')
  const { renderToString } = await import('vue/server-renderer')
  const server = await createServer({ configLoader: 'native', optimizeDeps: { noDiscovery: true, include: [] }, server: { middlewareMode: true, watch: null, ws: false }, appType: 'custom' })
  try {
    const { default: ReportContent } = await server.ssrLoadModule('/src/components/ReportContent.vue')
    const report = createCitationReport({ analysis: { answer: 'PDB | 方法\n--- | ---\n7S8L[rcsb:1] | <img src=x onerror=alert(1)>' }, sources: [{ source: 'rcsb', records: [{ identifier: '7S8L' }] }] })
    const html = await renderToString(createSSRApp(ReportContent, { tokens: report.tokens }))
    assert.match(html, /<table class="report-table">/)
    assert.equal((html.match(/<th scope="col"/g) || []).length, 2)
    assert.equal((html.match(/<td /g) || []).length, 2)
    assert.match(html, /href="https:\/\/www.rcsb.org\/structure\/7s8l"/)
    assert.match(html, /title="RCSB PDB/)
    assert.match(html, /\[1\]<\/a>/)
    assert.match(html, /&lt;img/)
    assert.ok(!html.includes('<img'))
  } finally { await server.close() }
})
