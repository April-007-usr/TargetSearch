# TargetSearch 七步调研工作台

输入靶点后点击“开始生成”，统一执行“身份核验 → 官方 API 采集 → DeepSeek 证据分析写作”，并显示执行状态及最终结果。

当前后端接入第一步“靶点身份与可药性”、第二步“生物学与通路”和第三步“PDB结构实查”。共享身份核验成功后，三个独立分支按现有线程池容量并发执行，分别更新节点状态；第4、5、6、7步跳过。第二步先采集PubMed年度统计及题录/摘要，再由BiologyAgent自主选择补查工具生成第二章。只要有分支结果可保留，整体任务为PARTIAL，不代表完成七步；三个分支均执行异常则为FAILED，仍保存身份与诊断。来源部分失败或模型失败时保留成功数据、章节与缺口。

结果区提供执行结果、数据来源和执行记录三个视图，可导出分析正文或下载完整JSON。任务编号保存在sessionStorage，同一标签页刷新后恢复查询，不再次提交或调用模型。执行日志由本次查询观察到的状态生成，不是完整的持久事件日志。

前端完成展示特例：模型及各章节生成成功、其他来源正常，仅OMIM未配置或失败时，本次已接入步骤显示“已完成”，同步调整步骤标记及完成数。明确达到请求数量上限的PubMed候选选择不视为额外失败；其他来源失败或非预期截断、章节失败、取消等仍按原状态显示。OMIM来源详情、后端任务和下载JSON保留原始状态，不改写成采集成功；尚未接入的步骤继续显示未执行。

第一步的OMIM豁免独立判断：第一章三个小节与第一步其余数据源均成功时，其他章节失败不导致第一步重新显示部分完成。整体仍如实显示其他章节的失败，在进度区及结束日志指出具体小节和原因；后台原始节点状态保持不变。

## 启动

后端以 TargetSearch 为工作目录，在 IDE 运行 TargetSearchApplication（Java 17）。复制根目录 .env.example 为 .env，填入 DEEPSEEK_API_KEY，并确认 DEEPSEEK_BASE_URL、DEEPSEEK_MODEL 可用。已有 .env 无需覆盖。修改配置后重启后端。

异步入口需要Redis。先启动Redis，默认连接127.0.0.1:6379、数据库0；可在.env设置REDIS_HOST、REDIS_PORT、REDIS_PASSWORD和REDIS_DATABASE。RESEARCH_TASK_RETENTION默认PT24H，表示终态任务和结果保留24小时；活跃任务不过期，查询不续期。Redis自身重启后的数据保留取决于其持久化配置。任务存储不可用时接口返回503，不回退到模拟数据。

前端在 frontend 目录运行 npm.cmd install、npm.cmd run dev，访问 http://127.0.0.1:5173。

前端 .env 设置 VITE_API_BASE_URL=/api。开发服务器将 /api 转发到 http://localhost:8080，可通过 API_PROXY_TARGET 修改后端地址；修改后重启前端开发服务器。当前工作台始终请求真实后端，不使用原有 VITE_USE_MOCK 开关。生产部署需要配置 /api 反向代理。

## 当前入口

一次“开始生成”只提交一次POST /api/research/tasks，返回202及taskId。后端Controller委托ResearchOrchestrator，使用独立工作流线程池核验一次身份，再分别调度第一、二、三步；采集池和模型池分开使用。默认工作流3线程、队列8，采集8线程、队列64，模型3线程、队列16；可通过research.executors下workflow/source/llm的threads和queue-capacity配置，也可通过RESEARCH_WORKFLOW_THREADS和RESEARCH_WORKFLOW_QUEUE_CAPACITY配置工作流容量。三个分支具备同时运行的容量，但所有任务共享各线程池；第一章小节在各自数据就绪后即可分析，不再统一等待全部来源。门槛提交被拒绝则任务失败；单分支提交被拒绝则该节点失败，其他分支继续。均不在HTTP请求线程运行采集或模型。

编排器采用FutureTask跟踪实际执行工作，以CompletableFuture.thenCombine衔接最终汇总；身份门槛提交完两个分支后立即释放线程，不等待本池子任务，因此单工作线程配置也不会因父子任务互等而死锁（但会串行执行分支）。结构分支不等待第一步来源或模型结束。调用链为resolveIdentity → 两分支collectAfterIdentity（共享同一个Resolved）→ 结构分支采集后调用StructureAgent。

结果沿用CollectionResult：sources按身份来源、第一步新增来源、结构来源顺序合并，重复的HGNC/UniProt只保留一份，不重排来源records；analysis拼接成功正文和结构清单，保留1.x及3.x小节的独立状态、输入覆盖。方法口径按identity_/structure_命名空间合并，方法引用仍可追溯。CollectionResult.status说明两个已接入分支的采集完整性；analysis.status说明分析生成情况；ResearchTask.status说明七步任务范围，三者分开。analysis.elapsedMs为分支分析耗时之和（可能重叠），result.elapsedMs为整项任务实际耗时，不含排队。终态和汇总结果通过现有CAS原子写入Redis，无需迁移存储格式；运行期间只查询小型状态，两个分支均终结后读取汇总结果。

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

## 第三步的结构检索客户端

`client/RcsbClient.java`提供`collect(uniprotAccession)`及带取消检查的重载，返回现有`SourceResult`，source为rcsb。上游先核验身份，再传入UniProt主accession；客户端不重复查HGNC或UniProt，也不调用模型。

按[RCSB Search API](https://search.rcsb.org/#search-by-uniprot-accession)使用UniProt数据库名与accession精确匹配，返回实验结构的entry编号；保留identifier、score及其他搜索命中字段。搜索分数不解释为结构质量或可药性评分。HTTP 204与明确的零命中返回NO_HITS；错误、结果类型不符、分页重复或总数变化返回FAILED，保留此前取得的数据及审计。达到页数上限时complete=false，不宣称结果完整。

端点为research.collection.endpoints.rcsb，默认https://search.rcsb.org/rcsbsearch/v2/query；复用page-size、max-pages、timeout及通用HTTP来源60秒预算。分页按rcsb_id排序，保留POST请求体、时间和状态；每页前后检查取消，不自动重试。支持传统及扩展PDB编号，由StructureService继续获取PDBe详情，采集结束后由StructureAgent分析。

本地替身测试：`mvn -Dtest=RcsbClientTest test`。官方接口验证默认跳过，显式启用：`mvn -Dtest=RcsbClientTest#queriesOfficialSearchApiWithoutCallingAnyModel -Dresearch.rcsb.live=true test`，只查RCSB，不调用模型。

`client/PdbeClient.java`查询单个PDB条目的`summary`、`experiment`、`ligand_monomers`和`publications`，提供`collect(pdbId)`及带取消检查的重载。端点为`research.collection.endpoints.pdbe`，默认`https://www.ebi.ac.uk/pdbe/api/pdb/entry`，复用通用HTTP客户端的超时、响应大小限制和每条目60秒总预算，不自动重试。

返回source=pdbe的`SourceResult`，records最多一条：`pdbId`、`summary`、`experiment`、`ligandMonomers`、`publications`；各数组保留官方原始字段，缺失分辨率或DOI不填零、不补造。metadata.datasets分别记录四个接口的状态、完整性、记录数和1-based requestIndex，关联请求审计。某个详情失败时继续查询其他详情并保留成功数据，整体为FAILED、complete=false。

摘要404或明确空数组仅表示PDBe摘要未返回，不据此判断RCSB不存在该结构，其余详情不再查询。摘要有效时，配体/论文接口404或明确空数组记为该接口NO_HITS；若摘要显示存在配体实体、配体接口却无数据，则保留为失败缺口。实验详情无数据也保留为失败，不代入零分辨率。非聚合物配体接口不覆盖所有肽类/聚合物配体，不能直接判定apo/holo。传统编号的`pdb_0000`扩展别名可映射到对应旧编号，真正的扩展编号保持原样。

PDBe客户端通过StructureService及ResearchOrchestrator接入第三步，页面展示汇总结果。替身测试：`mvn -Dtest=PdbeClientTest test`；显式官方验证：`mvn -Dtest=PdbeClientTest#queriesOfficialPdbeDetailsWithoutCallingAnyModel -Dresearch.pdbe.live=true test`，只查询PDBe，不调用模型。[PDBe官方说明](https://www.ebi.ac.uk/pdbe/pdbe-rest-api)。

### 结构采集服务

`service/StructureService.java`提供`collect(identity)`、`collect(identity, requestId, cancelled)`和`collectAfterIdentity(target, requestId, resolved, cancelled)`。identity必须来自HGNC/UniProt身份核验；推荐将共享的`TargetIdentityResolver.Resolved`传入collectAfterIdentity，保留身份来源记录与审计，避免重复核验。身份未通过时返回IDENTITY_UNRESOLVED，不访问结构来源。返回沿用CollectionResult，analysis为null；本模块仅采集，不调用模型、不写Redis或任务状态。

调用方应在workflowExecutor等独立协调线程中调用该服务，不能在sourceExecutor中等待本服务。RCSB查询与PDBe查询都提交给现有sourceExecutor（即collectionExecutor，同一个ThreadPoolExecutor），不另建线程池。先完成RCSB清单查询，再按滑动窗口提交PDBe条目，每个条目内部四类详情仍顺序执行。`research.collection.structure-parallelism`默认4（环境变量STRUCTURE_PARALLELISM，范围1至32），限制每次结构采集的在途条目数；全部任务共享的实际线程数和队列仍由sourceExecutor控制。线程池饱和时明确记录失败，不在调用线程执行HTTP，也不自动重试。

sources包含已有身份来源、rcsb及汇总的唯一pdbe来源。PDBe records按RCSB清单顺序保存，每个条目保留原始详情数组；metadata.entries逐条保存rcsbIdentifier、原始状态、完整性、原始metadata、limitations以及1-based recordStartIndex/requestStartIndex。metadata.entries内datasets.requestIndex已调整为汇总pdbe.requests中的1-based位置，客户端原始metadata不变。pdbe.total表示RCSB报告的结构总数（-1为未知），不等于已成功取得详情的数量；requestedEntries和recordedEntries披露实际覆盖。

完整的RCSB零命中只返回rcsb，不请求PDBe，也不编造PDBe查询结果。RCSB分页失败或达到上限时仍查询已经取得的条目，最终返回PARTIAL。已被RCSB命中但PDBe摘要无返回也保留为缺口，不能据此断言没有结构。部分详情失败不影响其他条目，保留成功或部分成功的原始数据与审计；只有清单完整且全部条目详情完整，才返回COLLECTED。每个来源任务开始/结束打印taskId、source、条目标识、线程与耗时。取消在协调等待及客户端边界检查，取消时尝试中断在途任务；不保证远端HTTP请求立即停止。线程池关闭时停止等待未执行的任务，并保留已完成结果。

服务测试：`mvn -Dtest=StructureServiceTest test`，使用真实有界线程池及替身客户端验证窗口上限、单线程池协调、乱序完成后的记录/审计顺序、部分失败、拒绝、取消和关闭；不调用外部API或模型。ResearchOrchestrator已接入StructureService并在采集后调用StructureAgent。

### 第三步结构分析Agent

`agents/StructureAgent.java`分析StructureService返回的证据快照。入口为`analyze(collected)`或`analyze(collected, cancelled)`，也支持与IdentityAgent一致的`analyze(requestId, identity, sources[, cancelled])`形式。返回现有Analysis，不修改原始CollectionResult或sources；调用方负责后续将分析结果与采集结果组装。未核验身份拒绝分析；没有结构来源则保留说明，不调用模型。

第三章固定分三个小节：`3.1 实验结构检索与清单`、`3.2 结构缺口与SBDD机会`、`3.3 预测模型与同源结构替代`，分别对应题目的三项要求。3.1由程序按全部已采集RCSB条目顺序展示PDB编号、实验方法、分辨率、非聚合物配体、DOI及详情状态；字段过长时省略显示，完整内容仍在原始JSON。3.2通过现有llmExecutor调用一次DeepSeek，最多2200输出tokens并关闭thinking，专门分析覆盖、缺口与有前提的SBDD机会。3.3当前由程序根据实际检索状态说明替代路径的适用性与未采集项：有实验命中时注明不触发；完整零命中时以[推断]说明替代路径并明确替代分析未完成；检索失败/不完整时不能断言没有结构。3.3的COMPLETED仅表示状态说明已生成，不代表预测/同源证据已补全。模型失败时三个小节仍保留，3.2展示失败说明，3.1与3.3正文保留。

3.2现已采用Agent工具调用回路：初始请求带RCSB/PDBe工具名称、描述和参数Schema，模型按需请求工具，由应用执行并回传结果，再由模型继续分析；无需补查时仍一次模型调用。没有HTTP/模型失败自动重试；每个后续工具回传会带来下一轮模型请求。同步入口由workflowExecutor等独立协调线程调用，不能占用llmExecutor等待自身子任务。

tools/StructureToolExecutor仅开放已绑定的search_experimental_structures和get_pdb_details。完整有效的已有查询/详情复用本次缓存，额外HTTP使用sourceExecutor；跨任务身份、未知PDB候选、额外参数均拒绝。预测模型、同源序列检索及StepSearch尚未接通，仍列为不可用。默认最多6次工具调用、单工具25秒、Agent总预算120秒，可通过research.structure-agent配置。每次请求独立计数，达到预算停止回路，保留已完成结果。

新增证据使用structure-tools:序号，按工具完成顺序保存原始SourceResult、参数、状态、缓存标记、耗时及请求审计，原始rcsb/pdbe记录编号不变。Analysis.toolSources保留工具来源，ResearchOrchestrator将它汇入sources并保存Redis；旧Analysis JSON缺少toolSources时按空列表读取。工具输出给模型移除请求审计，超过24000字符则仅提供状态/省略说明，原始结果仍可下载。前端数字引用只链接该次工具调用的来源，不借用其他调用的URL。

结构来源总体FAILED时，仍按条目映射及各详情接口的complete/status保留可用字段。PDBe records通过metadata.entries中的recordStartIndex和PDB编号匹配，只有与RCSB命中一致、接口有效的详情可作为结构事实；失败详情即使残留原始字段也不传给模型。RCSB/PDBe每源代表记录预算24000字符，按原始位置编号；每个详情最多提供前16条、嵌套数组/对象最多16项，超过600字符的单字段整体省略。projectionLimits、InputCoverage与统计披露覆盖，原始records不变；完整条目清单与模型看到的代表记录范围分别处理。统计只说明记录数与验证覆盖，不计算apo/holo、药理类别或结构质量评分。

提示词位于`src/main/resources/prompts/third_structure/`：analysis-system.txt、analysis-user.txt、chapter-framework.txt与evidence-methods.json。要求区分未命中、查询失败和科学证据不足；不凭配体有无判断apo/holo或激动/拮抗，不补造分辨率、DOI及状态缺口。AlphaFold、ESM和同源结构当前未采集，3.3仅说明适用性及待补查项，不能声称已取得替代证据。当前第三章分三节，后续最终简报可由报告组装器按最终模板重组。

模型引用必须来自本次rcsb/pdbe记录、状态、统计及身份/方法白名单，至少关联一条结构来源引用；跨章节、未提供记录、纯数字引用、无引用及截断输出均失败。数字编号仍由前端展示层生成。模型失败、超时、线程池拒绝/关闭时，Analysis为FAILED或TIMED_OUT，保留3.1清单与3.2失败说明；COMPLETED只表示分析生成成功，不覆盖原采集完整性。取消传播CancellationException，协调等待与模型返回后均检查取消，并尝试中断在途任务；不能保证远端请求立即停止。

测试：`mvn -Dtest=StructureAgentTest test`。本地HTTP替代模型和官方API，验证StructureService→StructureAgent的数据契约、字段/记录裁减、部分失败、引用隔离、超时、拒绝、取消（含迟到结果）及关闭；默认不消耗真实模型额度。当前已通过ResearchOrchestrator接入任务与页面。RCSB/PDBe记录引用按各自PDB编号链接到对应条目，不使用另一条记录的查询URL；悬停显示数字引用的来源链接。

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

核心调用：ResearchTaskController → ResearchOrchestrator → IdentityCollectionService.resolveIdentity；核验成功后并行启动IdentityCollectionService.collectAfterIdentity → IdentityAgent，以及StructureService.collectAfterIdentity → StructureAgent。各分支内部复用OfficialApiHttpClient与对应客户端，模型分别使用llmExecutor。原IdentityCollectionController同步调试接口仍只运行第一步。

IdentityCollectionIntegrationTest使用本地HTTP替身覆盖身份交叉核验、分页、部分失败、密钥处理，以及采集后三个小节调用、证据输入、模型错误/超时、无效引用、截断回答和超长字段精简；不访问外部API或真实模型。

## 第一部分的证据分析与提示词

IdentityCollectionService在所有来源汇总后委托agents/IdentityAgent.java分析。IdentityAgent加载提示词、调用IdentityEvidenceService准备分节证据，在llmExecutor中为三个小节分别调用ChatClient，校验回答、引用与截断并组装正文；当前没有工具回路或二次检索。1.1接收HGNC/UniProt/Ensembl/InterPro，1.2接收Open Targets汇总与遗传明细，1.3接收GWAS/OMIM/ClinVar；共同提供已核验身份。提示词统一放在src/main/resources/prompts/first_targetIndentity/：analysis-system.txt、analysis-user.txt与chapter-framework.txt要求“先给判断—选择关键证据—解释科学含义—说明边界”，正文不重复API字段、采集数和裁减路径。sectionId/sectionTitle限定范围，程序组装标题和chapter-footer.txt结语。修改后重启后端。

IdentityEvidenceService保留章节相关字段，剥离大体积引用列表及重复嵌套数据。每源代表记录预算24,000字符；UniProt保留FUNCTION（4000字符）、ACTIVITY REGULATION（2400）、TISSUE SPECIFICITY（1600）、SIMILARITY（1200）及亚细胞定位，其他自由文本默认600字符。超长文本按完整句边界保留；单句超预算时明确省略，不在句子中途裁断。嵌套数组最多32项，裁减位置在projectionLimits披露。原始records不改变。

程序遍历全部可用的已采集记录生成statistics。ClinVar按胚系、临床影响、致癌性分别提供classificationGeneReviewCrossTab：分类×单/多基因×审核状态×变异类型的直接联合统计；最多展示80个组合，其他组合总数明确披露。另提供byGeneScope中各基因范围的明确分类计数。模型不再接收容易与单基因分组混淆的全局边际分类/审核计数，但完整统计仍保留在inputCoverage用于审计。代表记录优先覆盖联合组合。Open Targets区分关联汇总与明细统计，并明确文献来源不是遗传来源。统计只覆盖已采集记录，FAILED/NOT_CONFIGURED不提供生物学事实。

evidence-methods.json向模型提供官方标签定义、来源类型、GWAS统计解释及原始出处。methods:interpretation仅支持方法定义，不能支持本靶点新事实；完整口径同时返回analysis.interpretationGuide以便下载核对。GWAS有效p值由程序补充科学计数法、数量级和与通用阈值的比较，不能据此推断效应大小或因果。只有方法引用而没有本靶点证据的回答不能通过验证。

模型以[identity:verified]、[gwas:1]、[open-targets:metadata]等编号关联证据。序号对应返回sources中该来源records的原始1-based位置，不随抽样重编号；[omim:status]等状态引用仅支持采集状态、数量和缺口，[clinvar:summary]等统计引用仅支持程序提供的统计，不能代替具体变异证据。每个小节有独立的allowedEvidenceIds白名单，禁止跨小节引用未提供证据。程序检查引用、空回答和截断；这些校验不代替科学含义的人工审核。

三个小节沿用配置的DeepSeek模型名，每次最多2000输出tokens并关闭thinking；不自动重试。三个调用在采集完成后并行执行，使用有界线程池。

analysis包含status、answer、elapsedMs、message、inputCoverage和sections；sections分别记录三个小节的状态、正文、耗时及输入覆盖。三个小节均成功才返回COMPLETED；任一失败返回HTTP502，任一超时返回504，成功小节与原始采集数据仍保留。answer只拼接成功小节，页面明确显示各节状态，不能当作完整第一章。采集状态独立保留COLLECTED/PARTIAL。身份未通过时analysis为null且不调用模型。
