# TargetSearch 七步调研工作台

输入靶点后点击“开始生成”，统一执行“身份核验 → 官方 API 采集 → DeepSeek 证据分析写作”，并显示执行状态及最终结果。

当前后端仅接入第一步“靶点身份与可药性”。运行时高亮第 1 步，成功后显示完成 1 / 7 步，第 2–7 步显示“待接入”；不会模拟未实现步骤的进度。来源部分失败时仍显示分析和采集缺口；模型失败时保留后端已返回的数据。

结果区提供执行结果、数据来源和执行记录三个视图，可导出分析正文或下载完整 JSON。页面状态仅保存在本次浏览器会话内存中，刷新后不会恢复。

## 启动

后端以 TargetSearch 为工作目录，在 IDE 运行 TargetSearchApplication（Java 17）。复制根目录 .env.example 为 .env，填入 DEEPSEEK_API_KEY，并确认 DEEPSEEK_BASE_URL、DEEPSEEK_MODEL 可用。已有 .env 无需覆盖。修改配置后重启后端。

前端在 frontend 目录运行 npm.cmd install、npm.cmd run dev，访问 http://127.0.0.1:5173。

前端 .env 设置 VITE_API_BASE_URL=/api。开发服务器将 /api 转发到 http://localhost:8080，可通过 API_PROXY_TARGET 修改后端地址；修改后重启前端开发服务器。当前工作台始终请求真实后端，不使用原有 VITE_USE_MOCK 开关。生产部署需要配置 /api 反向代理。

## 当前入口

一次“开始生成”只提交一次 POST /api/research/identity/collect，不轮询，不自动重试。前端最多等待 300 秒。“停止等待”仅中断浏览器等待，不能保证后端采集或模型调用终止；再次生成会发起新的请求。

旧的 POST /api/research/tasks 单次模型接口及 ResearchService 已移除，当前统一使用身份采集与分析接口。

## 文件

- frontend/src/App.vue：生成入口、七步状态、执行结果、来源与记录视图。
- frontend/src/data/workflow.js：七步名称及数据来源状态映射。
- frontend/src/services/workflow.js：单次请求、超时及失败数据保留。
- frontend/src/composables/useWorkflow.js：执行状态、停止等待及本次日志。
- frontend/src/style.css：桌面与移动端布局。

模型回答按纯文本显示，不执行返回的 HTML。

## 验证

IdentityCollectionIntegrationTest 使用本地 HTTP 服务替代官方 API 和 DeepSeek，覆盖当前身份采集与分析链路，不使用真实密钥。

前端构建：npm.cmd run build。请求逻辑测试：node --test tests/workflow.test.js，覆盖单次提交、部分失败数据保留、身份未通过、空回答及非法输入。

## 身份核验与官方API采集

在上方输入靶点，然后点击“开始生成”。这个入口始终访问真实后端。身份核验成功后，先等所有来源采集结束，再调用一次DeepSeek进行分析写作。

POST /api/research/identity/collect，请求：{"target":"MRGPRX2"}。

第一版仅支持人类基因标准符号、别名或旧符号。先通过HGNC获取标准符号及跨库ID，再核验UniProt人类、reviewed、标准基因名、唯一accession和HGNC交叉引用。无命中、歧义、物种/编号不一致或身份源失败时停止后续采集，返回422和已有的来源状态。

核验通过后在固定线程池并行采集Ensembl、InterPro、Open Targets、GWAS Catalog、OMIM、ClinVar。HGNC/Ensembl/InterPro用于补全题目所需的命名、坐标、家族与结构域；其余为题目指定来源。原始记录中的字段与分类口径保持原样，与analysis中的模型分析分开返回。

成功返回identity、sources、limitations、requestId及elapsedMs。每个来源包含status（SUCCESS/NO_HITS/FAILED/NOT_CONFIGURED）、complete、total（-1表示未知）、records、metadata、requests、limitations。全来源采集完整返回COLLECTED，否则返回PARTIAL；PARTIAL仍会保留成功来源和已采集分页。采集成功不等于证据已核验或足以支持因果结论。

Open Targets使用26.12新GraphQL地址，保留小分子tractability及各疾病的score/datasourceScores，综合score不解释为遗传评分。GWAS使用REST v2的mapped_gene和extended_geneset=false，位置映射不等于因果关系。ClinVar使用基因名检索后分页获取esummary摘要，保留变异分类、基因列表和审核等原始字段；多基因记录不归因于单一靶点。

OMIM需要服务端OMIM_API_KEY。缺少密钥返回NOT_CONFIGURED，既不请求OMIM，也不替换为媒体资料。密钥放请求头，不进入返回的查询审计。真实OMIM访问需要自行获得有效密钥。

默认每页20条、最多20页，每次请求20秒，每个来源约60秒采集预算；达到上限显式标为未完整。NCBI和GWAS有进程内限速，HTTP请求不自动重试。单次响应体最多2MB；超时覆盖完整响应体。前端最多等待300秒，停止等待不保证后端采集或模型调用立即终止。

配置位于application.yaml的research.collection：timeout、page-size、max-pages、omim-api-key及endpoints。端点覆盖仅供可信服务端配置和本地测试，前端不能指定请求URL。响应保留原始记录及查询审计，不写入Redis。页面每源最多预览3条记录，可下载全部已采集JSON；刷新后需重新采集或查看下载文件。

核心文件：IdentityCollectionController → IdentityCollectionService → TargetIdentityResolver / IdentitySourceClients → OfficialApiHttpClient → IdentityCollectionService中的ChatClient模型调用。

IdentityCollectionIntegrationTest使用本地HTTP替身覆盖身份交叉核验、分页、部分失败、密钥处理，以及采集后单次模型调用、证据输入、模型错误/超时、无效引用、截断回答和超长记录输入限制；不访问外部API或真实模型。

## 第一部分的证据分析与提示词

IdentityCollectionService在所有来源结果汇总后，直接执行ChatClient.prompt().options(...).user(...).call().chatResponse()，没有工具回路或二次检索。提示词统一放在src/main/resources/prompts/first_targetIndentity/：analysis-system.txt、analysis-user.txt用于先采后写；chapter-framework.txt独立定义第一章的三个小节（身份与蛋白档案、Open Targets可药性与遗传评分、GWAS/OMIM/ClinVar人遗传学证据），通过chapterFramework参数注入用户提示词。修改框架或提示词后重启后端。

模型输入仅包含已核验身份、来源状态/完整性/数量/缺口及可用证据，不包含密钥、HTTP请求体或大体积原始快照。UniProt/HGNC/InterPro/OMIM做字段精简，各来源按12,000字符预算加入完整记录；metadata超过4,000字符时省略，不截断单条记录的JSON。FAILED/NOT_CONFIGURED来源记录不作为事实证据输入。analysis.inputCoverage显示每个来源实际提供的记录数和元数据情况；原始records不因模型预算而删减。

模型以[identity:verified]、[gwas:1]、[open-targets:metadata]等编号关联证据。序号对应返回sources中该来源records的1-based位置；[omim:status]等状态引用仅支持采集状态、数量和缺口说明。allowedEvidenceIds列出本次可引用编号。程序检查引用是否确实提供给了模型、回答是否为空、是否被输出长度限制截断；这些校验不代替科学含义的人工审核。不得将未配置OMIM、API失败或模型未读记录写成没有证据。

分析调用显式沿用配置的DeepSeek模型名，设置最多4000输出tokens并关闭thinking，以进行一次普通分析写作；不自动重试。

analysis包含status、answer、elapsedMs、message和inputCoverage。分析成功返回COMPLETED；采集状态仍独立保留COLLECTED/PARTIAL。模型调用/输出校验失败返回HTTP502，模型超时返回504，并保留全部已采集来源和失败说明，不自动重试。身份未通过时analysis为null且不调用模型。页面直接显示分析正文、分析状态和输入覆盖，下载JSON同时包含原始数据及分析结果。
