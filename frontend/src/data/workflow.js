// 名称对应附件“数据采集作业流程”，当前接入第一、二、三步。
export const workflowSteps = [
  { id: 'identity', title: '靶点身份与可药性', detail: '身份、官方数据与分析' },
  { id: 'biology', title: '生物学与通路', detail: '功能、通路与研究热度' },
  { id: 'structure', title: 'PDB 结构实查', detail: '结构、配体与结构缺口' },
  { id: 'indication', title: '适应症与证据分级', detail: '疾病关联与临床试验' },
  { id: 'competition', title: '竞争格局', detail: '管线与对标分子' },
  { id: 'strategy', title: '差异化策略', detail: '分子、适应症与递送' },
  { id: 'assessment', title: '综合评估', detail: '证据、机会与风险' },
]
export const sourceNames = { hgnc: 'HGNC', uniprot: 'UniProt', ensembl: 'Ensembl', interpro: 'InterPro', 'open-targets': 'Open Targets', 'open-targets-genetics': 'Open Targets 遗传研究证据', gwas: 'GWAS Catalog', omim: 'OMIM', clinvar: 'ClinVar', rcsb: 'RCSB PDB', pdbe: 'PDBe', 'structure-tools': '结构工具证据', pubmed: 'PubMed 题录与摘要', 'pubmed-search': 'PubMed 候选文献', 'pubmed-annual': 'PubMed 年度统计', 'biology-tools': '生物学工具证据' }
export const sourceStatuses = { SUCCESS: '采集成功', NO_HITS: '查询无命中', FAILED: '采集失败', NOT_CONFIGURED: '未配置' }
