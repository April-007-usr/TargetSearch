import test from 'node:test'
import assert from 'node:assert/strict'
import { createCitationReport } from '../src/services/citations.js'

const source = (name, records = [], requests = []) => ({ source: name, status: 'SUCCESS', records, requests })
const report = (answer, sources = [], extra = {}) => createCitationReport({ identity: { hgncId: 'HGNC:17983', uniprotAccession: 'Q96LB1', ensemblGeneId: 'ENSG00000183695' }, sources, analysis: { answer }, ...extra })

test('numbers by first appearance and reuses numbers across paragraphs and sections', () => {
  const result = report('第一节[hgnc:1][uniprot:1]\n第二节[hgnc:1]', [source('hgnc', [{ hgnc_id: 'HGNC:17983' }]), source('uniprot', [{ primaryAccession: 'Q96LB1' }])])
  assert.equal(result.text, '第一节[1][2]\n第二节[1]')
  assert.equal(result.references.length, 2)
  assert.ok(result.references[0].url.includes('HGNC:17983'))
  assert.equal(result.references[1].url, 'https://www.uniprot.org/uniprotkb/Q96LB1/entry')
  assert.ok(result.references[1].title.includes(result.references[1].url))
  assert.ok(result.markdown.includes('## 参考来源'))
  assert.ok(!result.markdown.includes('[uniprot:1]'))
})

test('understands grouped citations but preserves inference markers and ordinary text', () => {
  const result = report('【推断】[推断]A[hgnc:1， uniprot:1; hgnc:1]B', [source('hgnc', [{ hgnc_id: 'HGNC:1' }]), source('uniprot', [{ primaryAccession: 'P12345' }])])
  assert.equal(result.text, '【推断】[推断]A[1][2][1]B')
})

test('record numbers refer to the original full array rather than the first preview records', () => {
  const result = report('变异[clinvar:4]', [source('clinvar', [{ uid: '10' }, { uid: '20' }, { uid: '30' }, { uid: '40' }])])
  assert.equal(result.references[0].url, 'https://www.ncbi.nlm.nih.gov/clinvar/variation/40/')
})

test('statistics and status have distinct explanations and use real audit queries', () => {
  const url = 'https://www.ebi.ac.uk/gwas/rest/api/v2/associations?mapped_gene=MRGPRX2'
  const result = report('统计[gwas:summary]状态[gwas:status]', [source('gwas', [], [{ method: 'GET', url }])])
  assert.match(result.references[0].label, /统计/)
  assert.match(result.references[0].note, /程序/)
  assert.equal(result.references[0].url, url)
  assert.match(result.references[1].note, /仅支持采集状态/)
})

test('POST GraphQL queries link to target page instead of an unusable GraphQL URL', () => {
  const result = report('关联[open-targets:1][open-targets-genetics:summary]', [source('open-targets', [{ disease: { id: 'EFO_1' } }]), source('open-targets-genetics', [], [{ method: 'POST', url: 'https://api.platform.opentargets.org/graphql' }])])
  assert.ok(result.references.every(reference => reference.url === 'https://platform.opentargets.org/target/ENSG00000183695'))
})

test('missing or unconfigured records do not invent links or substitute another record', () => {
  const result = report('缺失[clinvar:99][omim:status][unknown:1]', [source('clinvar', [{ uid: '12' }]), { ...source('omim'), status: 'NOT_CONFIGURED' }])
  assert.equal(result.references.length, 3)
  assert.ok(result.references.every(reference => reference.url === null))
  assert.match(result.references[0].title, /未找到对应原始记录/)
  assert.match(result.references[1].title, /未配置/)
})

test('identity and methods resolve to their actual underlying source links', () => {
  const result = report('身份[identity:verified]方法[methods:interpretation]', [], {
    analysis: { answer: '身份[identity:verified]方法[methods:interpretation]', interpretationGuide: { scope: '方法定义', gwas: { source: 'https://www.ebi.ac.uk/gwas/docs/methods/criteria/', referenceSource: 'https://www.ebi.ac.uk/gwas/docs/faq/' } } },
  })
  assert.equal(result.references[0].urls.length, 2)
  assert.equal(result.references[1].urls.length, 2)
  assert.match(result.references[1].note, /不作为本靶点/)
})

test('unsafe URLs and credential-bearing URLs never become clickable citations', () => {
  for (const url of ['javascript:alert(1)', 'data:text/html,x', 'https://user:secret@example.com/', 'https://example.com/?api_key=secret', 'https://example.com/?token=secret', '/relative']) {
    const result = report('[gwas:1]', [source('gwas', [{ _links: { self: { href: url } } }], [{ method: 'GET', url }])])
    assert.equal(result.references[0].url, null)
    assert.ok(!result.references[0].title.includes('secret'))
  }
})

test('HTML stays plain text and raw evidence IDs are not mutated', () => {
  const original = { analysis: { answer: '<img src=x onerror=alert(1)>[uniprot:1]' }, sources: [source('uniprot', [{ primaryAccession: 'Q96LB1' }])] }
  const before = JSON.stringify(original)
  const result = createCitationReport(original)
  assert.equal(result.tokens[0].type, 'text')
  assert.equal(result.tokens[0].text, '<img src=x onerror=alert(1)>')
  assert.equal(JSON.stringify(original), before)
})

test('empty reports remain empty', () => {
  assert.deepEqual(createCitationReport(null), { tokens: [], references: [], text: '', markdown: '' })
})

test('structure citations link to the referenced entry rather than the first audit URL', () => {
  const result = report('清单[rcsb:2]详情[pdbe:2]', [
    source('rcsb', [{ identifier: '7VV6' }, { identifier: '7VV5' }]),
    source('pdbe', [{ pdbId: '7vv6' }, { pdbId: '7vv5' }], [{ method: 'GET', url: 'https://www.ebi.ac.uk/pdbe/api/pdb/entry/summary/7vv6' }]),
  ])
  assert.equal(result.references[0].url, 'https://www.rcsb.org/structure/7vv5')
  assert.equal(result.references[1].url, 'https://www.ebi.ac.uk/pdbe/entry/pdb/7vv5')
  assert.match(result.references[1].label, /PDBe/)
})

test('legacy aliases and genuine extended PDB identifiers retain the correct entry mapping', () => {
  const result = report('[rcsb:1][rcsb:2]', [source('rcsb', [{ identifier: 'PDB_00007VV6' }, { identifier: 'pdb_1000axyz' }])])
  assert.equal(result.references[0].url, 'https://www.rcsb.org/structure/7vv6')
  assert.equal(result.references[1].url, 'https://www.rcsb.org/structure/pdb_1000axyz')
})

test('invalid PDB identifiers do not substitute another entries audit link', () => {
  const result = report('[pdbe:1]', [source('pdbe', [{ pdbId: '../../invalid' }], [{ method: 'GET', url: 'https://example.org/summary/7vv6' }])])
  assert.equal(result.references[0].url, null)
  assert.match(result.references[0].note, /有效PDB编号/)
})

test('tool citations use that specific call result rather than another calls audit', () => {
  const result = report('[structure-tools:2]', [source('structure-tools', [
    { toolName: 'get_pdb_details', status: 'SUCCESS', result: { requests: [{ method: 'GET', url: 'https://example.org/7vv6' }] } },
    { toolName: 'get_pdb_details', status: 'SUCCESS', cached: true, _links: { self: { href: 'https://www.ebi.ac.uk/pdbe/entry/pdb/7vv5' } } },
  ], [{ method: 'GET', url: 'https://example.org/7vv6' }])])
  assert.equal(result.references[0].url, 'https://www.ebi.ac.uk/pdbe/entry/pdb/7vv5')
  assert.match(result.references[0].note, /复用/)
})

test('a failed tool without a source URL does not borrow another call link', () => {
  const result = report('[structure-tools:1]', [source('structure-tools', [
    { toolName: 'get_pdb_details', status: 'FAILED', result: { requests: [] } },
  ], [{ method: 'GET', url: 'https://example.org/another-call' }])])
  assert.equal(result.references[0].url, null)
  assert.match(result.references[0].note, /FAILED/)
})

test('biology tool citations use only the cited call sources and preserve batch paper links', () => {
  const result = report('[biology-tools:1][biology-tools:2][biology-tools:3]', [source('biology-tools', [
    { toolName: 'get_pubmed_details', status: 'SUCCESS', result: { records: [{ pmid: '101' }, { pmid: '102' }] } },
    { toolName: 'search_biology_sources', status: 'SUCCESS', result: { records: [{ sourceUrls: ['https://example.org/biology'] }] } },
    { toolName: 'search_biology_sources', status: 'FAILED', result: { records: [], requests: [] } },
  ], [{ method: 'GET', url: 'https://example.org/another-call' }])])
  assert.deepEqual(result.references[0].urls, ['https://pubmed.ncbi.nlm.nih.gov/101/', 'https://pubmed.ncbi.nlm.nih.gov/102/'])
  assert.equal(result.references[1].url, 'https://example.org/biology')
  assert.equal(result.references[2].url, null)
})
