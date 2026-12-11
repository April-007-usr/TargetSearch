// 仅为第一步的布局和交互示例，不包含已核验科学结论。
import { demoPrompts } from '../Prompts/demo-prompts.js'

export const researchSteps = [
  { title: '靶点身份与可药性', detail: '官方来源采集与模型分析', prompt: demoPrompts.identity },
  { title: '生成第一步报告', detail: '结果、来源与证据缺口', prompt: demoPrompts.report },
]
export const sourceEntries = [
  {
    "id": "S01",
    "name": "UniProt",
    "kind": "数据库入口",
    "description": "标准蛋白编号、蛋白家族与序列注释。",
    "url": "https://www.uniprot.org/",
    "status": "尚未查询"
  },
  {
    "id": "S02",
    "name": "HGNC",
    "kind": "数据库入口",
    "description": "标准基因名、跨库编号与染色体区带。",
    "url": "https://www.genenames.org/",
    "status": "尚未查询"
  },
  {
    "id": "S03",
    "name": "Ensembl",
    "kind": "数据库入口",
    "description": "基因组坐标、链方向与参考基因组版本。",
    "url": "https://www.ensembl.org/",
    "status": "尚未查询"
  },
  {
    "id": "S04",
    "name": "InterPro",
    "kind": "数据库入口",
    "description": "蛋白家族与关键结构域注释。",
    "url": "https://www.ebi.ac.uk/interpro/",
    "status": "尚未查询"
  },
  {
    "id": "S05",
    "name": "Open Targets",
    "kind": "数据库入口",
    "description": "可药性分层与按疾病组织的遗传关联评分。",
    "url": "https://platform.opentargets.org/",
    "status": "尚未查询"
  },
  {
    "id": "S06",
    "name": "GWAS Catalog",
    "kind": "数据库入口",
    "description": "变异与疾病性状关联及基因映射。",
    "url": "https://www.ebi.ac.uk/gwas/",
    "status": "尚未查询"
  },
  {
    "id": "S07",
    "name": "OMIM",
    "kind": "数据库入口",
    "description": "基因与遗传表型关系。",
    "url": "https://omim.org/",
    "status": "尚未查询"
  },
  {
    "id": "S08",
    "name": "ClinVar",
    "kind": "数据库入口",
    "description": "变异分类、审核状态及分类冲突。",
    "url": "https://www.ncbi.nlm.nih.gov/clinvar/",
    "status": "尚未查询"
  }
]
export function createDemoReport(target = 'MRGPRX2') {
  const template = {
  "target": "{{TARGET}}",
  "generatedAt": "2026-12-11T00:00:00Z",
  "mode": "mock",
  "summary": "本报告仅演示第一步靶点身份与可药性的展示，未调用数据源或大模型，所有信息均待采集与人工核验。",
  "judgments": [],
  "chapters": [
    {
      "id": "identity",
      "title": "靶点身份与可药性",
      "label": "第一步",
      "tag": "演示·未核验",
      "sourceIds": [
        "S01",
        "S02",
        "S03",
        "S04",
        "S05",
        "S06",
        "S07",
        "S08"
      ],
      "bullets": [
        "演示目标：{{TARGET}}；标准基因名、UniProt编号及物种待核验。",
        "蛋白家族、染色体定位与关键结构域待采集。",
        "Open Targets小分子可药性分层及遗传关联评分待查询。",
        "GWAS、OMIM、ClinVar人遗传学证据待采集；未查询不能解释为未命中。"
      ]
    }
  ],
  "pipelines": [],
  "sources": [
    {
      "id": "S01",
      "name": "UniProt",
      "kind": "数据库入口",
      "description": "标准蛋白编号、蛋白家族与序列注释。",
      "url": "https://www.uniprot.org/",
      "status": "尚未查询"
    },
    {
      "id": "S02",
      "name": "HGNC",
      "kind": "数据库入口",
      "description": "标准基因名、跨库编号与染色体区带。",
      "url": "https://www.genenames.org/",
      "status": "尚未查询"
    },
    {
      "id": "S03",
      "name": "Ensembl",
      "kind": "数据库入口",
      "description": "基因组坐标、链方向与参考基因组版本。",
      "url": "https://www.ensembl.org/",
      "status": "尚未查询"
    },
    {
      "id": "S04",
      "name": "InterPro",
      "kind": "数据库入口",
      "description": "蛋白家族与关键结构域注释。",
      "url": "https://www.ebi.ac.uk/interpro/",
      "status": "尚未查询"
    },
    {
      "id": "S05",
      "name": "Open Targets",
      "kind": "数据库入口",
      "description": "可药性分层与按疾病组织的遗传关联评分。",
      "url": "https://platform.opentargets.org/",
      "status": "尚未查询"
    },
    {
      "id": "S06",
      "name": "GWAS Catalog",
      "kind": "数据库入口",
      "description": "变异与疾病性状关联及基因映射。",
      "url": "https://www.ebi.ac.uk/gwas/",
      "status": "尚未查询"
    },
    {
      "id": "S07",
      "name": "OMIM",
      "kind": "数据库入口",
      "description": "基因与遗传表型关系。",
      "url": "https://omim.org/",
      "status": "尚未查询"
    },
    {
      "id": "S08",
      "name": "ClinVar",
      "kind": "数据库入口",
      "description": "变异分类、审核状态及分类冲突。",
      "url": "https://www.ncbi.nlm.nih.gov/clinvar/",
      "status": "尚未查询"
    }
  ],
  "verifications": [
    {
      "item": "靶点身份与遗传证据核验",
      "result": "未核验；请比对原始记录及采集状态。"
    }
  ],
  "humanNotes": ""
}
  return {
    ...template, target, generatedAt: new Date().toISOString(),
    chapters: template.chapters.map(chapter => ({ ...chapter, bullets: chapter.bullets.map(text => text.replaceAll('{{TARGET}}', target)) })),
  }
}
