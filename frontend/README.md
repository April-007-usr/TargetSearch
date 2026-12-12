# TargetSearch 七步调研工作台

输入靶点后点击“开始生成”，统一执行“身份核验 → 官方 API 采集 → DeepSeek 证据分析写作”，并显示执行状态及最终结果。

当前后端仅接入第一步“靶点身份与可药性”。页面按后端节点状态展示排队、运行、部分完成和失败；第2–7步未接入，结束时标为跳过。整体任务为PARTIAL，不代表完成七步。来源部分失败时仍显示分析和缺口；模型失败时保留已采集数据。

结果区提供执行结果、数据来源和执行记录三个视图，可导出分析正文或下载完整JSON。任务编号保存在sessionStorage，同一标签页刷新后恢复查询，不再次提交或调用模型。执行日志由本次查询观察到的状态生成，不是完整的持久事件日志。

## 启动

后端以 TargetSearch 为工作目录，在 IDE 运行 TargetSearchApplication（Java 17）。复制根目录 .env.example 为 .env，填入 DEEPSEEK_API_KEY，并确认 DEEPSEEK_BASE_URL、DEEPSEEK_MODEL 可用。已有 .env 无需覆盖。修改配置后重启后端。

异步入口需要Redis。先启动Redis，默认连接127.0.0.1:6379、数据库0；可在.env设置REDIS_HOST、REDIS_PORT、REDIS_PASSWORD和REDIS_DATABASE。RESEARCH_TASK_RETENTION默认PT24H，表示终态任务和结果保留24小时；活跃任务不过期，查询不续期。Redis自身重启后的数据保留取决于其持久化配置。任务存储不可用时接口返回503，不回退到模拟数据。

前端在 frontend 目录运行 npm.cmd install、npm.cmd run dev，访问 http://127.0.0.1:5173。

前端 .env 设置 VITE_API_BASE_URL=/api。开发服务器将 /api 转发到 http://localhost:8080，可通过 API_PROXY_TARGET 修改后端地址；修改后重启前端开发服务器。当前工作台始终请求真实后端，不使用原有 VITE_USE_MOCK 开关。生产部署需要配置 /api 反向代理。

## 当前入口

一次“开始生成”只提交一次POST /api/research/tasks，返回202及taskId。后端Controller委托ResearchOrchestrator，使用独立工作流线程池执行第一步；采集池和模型池分开使用。默认工作流2线程、队列8，采集8线程、队列64，模型3线程、队列16；可通过research.executors下workflow/source/llm的threads和queue-capacity配置。队列满时不在HTTP请求线程执行调研，创建的任务标记失败。

前端每1秒GET /api/research/tasks/{taskId}查询快照；任务结束后GET /api/research/tasks/{taskId}/result读取{task,result}。结果未就绪时返回202，终态返回200；拒绝、取消等情况result可为null。终态与结果原子写入同一个Redis Hash，结果不会早于状态丢失。每次HTTP请求超时15秒，提交和模型调用不自动重试；查询失败可点击“重新查询”，不会重新执行任务。

“取消任务”调用POST /api/research/tasks/{taskId}/cancel；取消成功才停止轮询，迟到结果不能覆盖取消状态。若提交尚未返回taskId，先等编号返回再请求取消。逻辑取消不保证立即中断已在途的HTTP请求和来源内部分页。刷新或离开页面只停止本地查询，不取消后台任务。

原POST /api/research/identity/collect保留为独立同步调试接口，页面不再调用它。

## 文件

- frontend/src/App.vue：生成入口、七步状态、执行结果、来源与记录视图。
- frontend/src/data/workflow.js：七步名称及数据来源状态映射。
- frontend/src/services/workflow.js：任务提交、轮询、结果查询和取消。
- frontend/src/composables/useWorkflow.js：页面状态、恢复查询、取消及本次日志。
- frontend/src/style.css：桌面与移动端布局。

模型正文使用转义文本渲染，不执行返回的HTML。正文证据ID按首次出现顺序显示为数字引用，同一证据沿用同一编号；悬停显示来源名称、说明和URL，点击在新标签页打开来源。正文下方可展开参考来源，Markdown导出沿用相同编号；原始JSON保留证据ID便于核验。统计、方法定义和采集状态分别标注，缺少对应记录或链接时明确提示，不替换为其他证据。引用转换测试：node tests/citations.test.js。

## 验证

IdentityCollectionIntegrationTest 使用本地 HTTP 服务替代官方 API 和 DeepSeek，覆盖当前身份采集与分析链路、三个小节的引用隔离、遗传明细的疾病范围与部分失败，以及 GWAS 临时故障重试。IdentityEvidenceServiceTest 覆盖注释保留、完整句裁减、ClinVar联合统计、p值数量级及代表记录。GwasLiveTest、OpenTargetsGeneticsLiveTest默认跳过，分别以research.gwas.live=true、research.ot.live=true显式启用官方API测试，不调用模型。IdentityWritingLiveTest默认跳过；research.writing.live=true时回放指定采集JSON，真实调用三次DeepSeek并输出样章，会使用模型额度。普通test不调用外部服务。

前端构建：npm.cmd run build。测试：node tests/workflow.test.js和node tests/useWorkflow.test.js，覆盖提交一次、状态轮询、失败数据保留、恢复查询、取消竞争和非法输入。后端ResearchTaskControllerTest覆盖任务接口，ResearchOrchestratorTest和TaskServiceTest覆盖异步执行及状态流转。

## 身份核验与官方API采集

在上方输入靶点，然后点击“开始生成”。这个入口始终访问真实后端。身份核验成功后，先等所有来源采集结束，再分别调用DeepSeek生成三个小节。

POST /api/research/identity/collect，请求：{"target":"MRGPRX2"}。

第一版仅支持人类基因标准符号、别名或旧符号。先通过HGNC获取标准符号及跨库ID，再核验UniProt人类、reviewed、标准基因名、唯一accession和HGNC交叉引用。无命中、歧义、物种/编号不一致或身份源失败时停止后续采集，返回422和已有的来源状态。

核验通过后在固定线程池并行采集Ensembl、InterPro、Open Targets关联汇总、GWAS Catalog、OMIM、ClinVar。Open Targets汇总完成后，以其中实际采集的明确疾病ID查询具体遗传证据；其他来源不等待该依赖链。HGNC/Ensembl/InterPro补全命名、坐标、家族与结构域。原始字段与分类口径保持原样，与analysis中的模型分析分开返回。

成功返回identity、sources、limitations、requestId及elapsedMs。每个来源包含status（SUCCESS/NO_HITS/FAILED/NOT_CONFIGURED）、complete、total（-1表示未知）、records、metadata、requests、limitations。全来源采集完整返回COLLECTED，否则返回PARTIAL；PARTIAL仍会保留成功来源和已采集分页。采集成功不等于证据已核验或足以支持因果结论。

Open Targets使用26.12新GraphQL地址：open-targets保留小分子tractability及疾病关联score/datasourceScores；open-targets-genetics独立保存研究/变异级明细，包括原始来源与类型、研究编号、样本量、变异、可信集、效应量、质量标记及文献编号（仅返回实际存在的字段）。具体证据查询8类人遗传来源，必须传入明确疾病范围；关联清单未完整时，明细即使查询完已知范围仍标为未完整。明细失败不抹掉关联汇总，不将失败视为无证据。GWAS位置映射不等于因果关系。ClinVar使用esummary摘要，不替代完整VCV/RCV。

OMIM需要服务端OMIM_API_KEY。缺少密钥返回NOT_CONFIGURED，既不请求OMIM，也不替换为媒体资料。密钥放请求头，不进入返回的查询审计。真实OMIM访问需要自行获得有效密钥。

默认每页20条、最多20页，普通来源每次请求20秒、每来源60秒预算。GWAS单次请求35秒、来源总预算90秒；连接/读取超时及HTTP429/500/502/503/504最多尝试2次（含首次），保留每次尝试的审计并遵守Retry-After；永久错误与响应校验失败不重试。达到预算或分页上限显式标为未完整。NCBI和GWAS有进程内限速，其余来源与模型请求不自动重试。单次响应体最多2MB；超时覆盖完整响应体。前端按任务编号轮询，不再以单个300秒请求等待完整流程；逻辑取消不保证在途调用立即终止。

配置位于application.yaml的research.collection：timeout、page-size、max-pages、gwas-timeout、gwas-budget、gwas-max-attempts、omim-api-key及endpoints。端点覆盖仅供可信服务端配置和本地测试，前端不能指定请求URL。异步任务将最终结果（含原始记录、模型输出及审计）保存到Redis，查询状态只读取小型快照。页面每源最多预览3条，可下载完整JSON；同一标签页刷新后恢复查询，超过保留期限返回404。同步调试接口仍只随响应返回结果。

核心调用：ResearchTaskController → ResearchOrchestrator → IdentityCollectionService（TargetIdentityResolver / IdentitySourceClients / OfficialApiHttpClient）→ IdentityAgent（IdentityEvidenceService字段精简与统计、三次ChatClient模型调用及引用校验）。原IdentityCollectionController同步调试入口仍复用同一采集服务。

IdentityCollectionIntegrationTest使用本地HTTP替身覆盖身份交叉核验、分页、部分失败、密钥处理，以及采集后三个小节调用、证据输入、模型错误/超时、无效引用、截断回答和超长字段精简；不访问外部API或真实模型。

## 第一部分的证据分析与提示词

IdentityCollectionService在所有来源汇总后委托agents/IdentityAgent.java分析。IdentityAgent加载提示词、调用IdentityEvidenceService准备分节证据，在llmExecutor中为三个小节分别调用ChatClient，校验回答、引用与截断并组装正文；当前没有工具回路或二次检索。1.1接收HGNC/UniProt/Ensembl/InterPro，1.2接收Open Targets汇总与遗传明细，1.3接收GWAS/OMIM/ClinVar；共同提供已核验身份。提示词统一放在src/main/resources/prompts/first_targetIndentity/：analysis-system.txt、analysis-user.txt与chapter-framework.txt要求“先给判断—选择关键证据—解释科学含义—说明边界”，正文不重复API字段、采集数和裁减路径。sectionId/sectionTitle限定范围，程序组装标题和chapter-footer.txt结语。修改后重启后端。

IdentityEvidenceService保留章节相关字段，剥离大体积引用列表及重复嵌套数据。每源代表记录预算24,000字符；UniProt保留FUNCTION（4000字符）、ACTIVITY REGULATION（2400）、TISSUE SPECIFICITY（1600）、SIMILARITY（1200）及亚细胞定位，其他自由文本默认600字符。超长文本按完整句边界保留；单句超预算时明确省略，不在句子中途裁断。嵌套数组最多32项，裁减位置在projectionLimits披露。原始records不改变。

程序遍历全部可用的已采集记录生成statistics。ClinVar按胚系、临床影响、致癌性分别提供classificationGeneReviewCrossTab：分类×单/多基因×审核状态×变异类型的直接联合统计；最多展示80个组合，其他组合总数明确披露。另提供byGeneScope中各基因范围的明确分类计数。模型不再接收容易与单基因分组混淆的全局边际分类/审核计数，但完整统计仍保留在inputCoverage用于审计。代表记录优先覆盖联合组合。Open Targets区分关联汇总与明细统计，并明确文献来源不是遗传来源。统计只覆盖已采集记录，FAILED/NOT_CONFIGURED不提供生物学事实。

evidence-methods.json向模型提供官方标签定义、来源类型、GWAS统计解释及原始出处。methods:interpretation仅支持方法定义，不能支持本靶点新事实；完整口径同时返回analysis.interpretationGuide以便下载核对。GWAS有效p值由程序补充科学计数法、数量级和与通用阈值的比较，不能据此推断效应大小或因果。只有方法引用而没有本靶点证据的回答不能通过验证。

模型以[identity:verified]、[gwas:1]、[open-targets:metadata]等编号关联证据。序号对应返回sources中该来源records的原始1-based位置，不随抽样重编号；[omim:status]等状态引用仅支持采集状态、数量和缺口，[clinvar:summary]等统计引用仅支持程序提供的统计，不能代替具体变异证据。每个小节有独立的allowedEvidenceIds白名单，禁止跨小节引用未提供证据。程序检查引用、空回答和截断；这些校验不代替科学含义的人工审核。

三个小节沿用配置的DeepSeek模型名，每次最多2000输出tokens并关闭thinking；不自动重试。三个调用在采集完成后并行执行，使用有界线程池。

analysis包含status、answer、elapsedMs、message、inputCoverage和sections；sections分别记录三个小节的状态、正文、耗时及输入覆盖。三个小节均成功才返回COMPLETED；任一失败返回HTTP502，任一超时返回504，成功小节与原始采集数据仍保留。answer只拼接成功小节，页面明确显示各节状态，不能当作完整第一章。采集状态独立保留COLLECTED/PARTIAL。身份未通过时analysis为null且不调用模型。
