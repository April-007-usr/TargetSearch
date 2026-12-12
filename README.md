当前页面已接入异步任务接口：先共享核验HGNC/UniProt身份，再调度第一步身份与可药性剩余流程、第二步生物学文献采集及分析、第三步PDB结构采集及分析。三个分支相互独立，workflowExecutor默认3个协调线程、队列8；单任务的三个分支具有同时运行的容量，多任务共享线程池并有界排队。来源池仍为8线程、模型池仍为3线程，并发分支不代表所有HTTP或模型调用同时执行。前端轮询真实节点状态，任务快照及汇总证据、章节存入Redis；第4至7步跳过，整体为部分完成。启动和接口说明见 frontend/README.md。

第一章按小节依赖就绪后立即提交模型：1.1等待HGNC、UniProt、Ensembl、InterPro；1.2等待Open Targets关联及其派生遗传证据；1.3等待GWAS、OMIM、ClinVar。来源采集与其他小节分析可以重叠，模型线程不等待来源Future。Open Targets遗传证据仍在关联返回后提交到来源池；所有来源与小节最终结束后，才按原来源顺序及1.1/1.2/1.3顺序组装结果。一个来源异常转为该来源的失败快照，其他来源及小节继续。取消会停止依赖后的提交，并中断实际来源/模型Future；线程池关闭时不无限等待已出队的未执行任务。日志记录taskId、小节依赖就绪、来源及实际工作线程。

工作流容量可通过`RESEARCH_WORKFLOW_THREADS`与`RESEARCH_WORKFLOW_QUEUE_CAPACITY`配置，或使用`research.executors.workflow.threads/queue-capacity`。NCBI共享限速、PubMed重试及各Agent总预算继续生效；不会因为三个分支并发而绕过限速。

数据采集作业流程共分七步，每一步对应一个agent流，调用线程池运行 ，七步中部分agent流可以并发
前端的一个靶点生成请求对应一个taskId
与模型交互的信息使用redis保存

.env 配置deepseek api key

tools 调用大模型时给大模型提供的工具

controller 接受前端的请求

client 访问相关网络api的http请求

service 业务逻辑，对应数据采集作业流程七步实现，在每个类里实现api查询，agent流实现

main\resources\prompts  存放所有给大模型的提示词，共有的提示词可以单独放置在当前文件夹下
main\resources\prompts\first_targetIndentity  第一步：靶点身份与可药性 专属提示词

agents 对应调用大模型的的不同任务

第二步的 `client/PubMedClient.java` 已通过BiologyService接入任务编排，仍保留独立采集入口：

```java
pubMedClient.collectAnnualCounts("MRGPRX2[Title/Abstract]"); // 最近25个完整年度，来源pubmed-annual
pubMedClient.search("MRGPRX2[Title/Abstract]", 20);          // 有界候选PMID，来源pubmed-search
pubMedClient.fetchDetails(List.of(pmid));                 // pmid取自检索结果；来源pubmed
```

三个入口都支持 `BooleanSupplier cancelled`；年度统计还可指定起止年（最多50年），若包含当前年则截至采集日并标记 `periodComplete=false`。检索式由上层依据已核验的身份、别名及物种范围构造，不由客户端自行扩展。失败年度列入 `metadata.missingYears`，不会填零；年度统计的 `total` 是应获取的年份行数，年度命中数之和不等于去重论文总数。

检索最多1000个候选、每批不超过100条，并受现有分页上限约束；详情每次最多200个PMID，按去重后的请求顺序返回。返回 `SourceResult` 包含请求审计、分页完整性与局限，详情的 `rawXml` 保留安全解析后重新序列化的单篇XML记录；摘要并非论文全文，也不提供被引次数。每个入口总请求预算120秒，复用现有请求超时、2MB响应上限与NCBI限速。临时失败仅重试同一GET，不重跑整个来源或模型；规则见下文。默认官方E-utilities端点可通过 `research.collection.endpoints.pubmed` 覆盖。接口依据：[NCBI E-utilities](https://www.ncbi.nlm.nih.gov/books/NBK25499/)、[PubMed日期检索说明](https://pubmed.ncbi.nlm.nih.gov/help/#searching-by-date)。

PubMed年度查询、候选分页和XML详情批次对HTTP 429/500/502/503/504及连接/超时失败默认最多重试3次（首次加重试共4次），等待1、2、4秒；若服务端Retry-After更长则尊重该值，单次等待超过30秒或不能容纳于来源120秒预算时停止，不提前忽略服务端等待要求。`PUBMED_MAX_RETRIES`可设0至3，`PUBMED_RETRY_DELAY`为初始等待（默认PT1S）；参数、响应格式/内容校验、400/401/403/404和缺配置错误不重试。成功年度/候选/批次不重跑，重试耗尽后保留已取得记录及缺失年份，不填零。每次HTTP尝试保存独立审计，记录requestIndex仍指向最终成功请求；metadata.retryCount、retryEvents、retryStopReason及日志披露重试和停止原因。取消/中断会停止后续重试，模型/工具整体调用不因此重新执行。

PubMed与ClinVar等官方NCBI请求共享进程内限速，默认最小间隔1秒，通过`NCBI_MIN_INTERVAL`配置（400ms至10s）。[NCBI官方用量说明](https://eutilities.github.io/site/API_Key/usageandkey/)按出口IP限制未携带API key的请求速率；降低本进程频率不能控制共享出口上的其他应用，因此仍可能限流。OMIM的NOT_CONFIGURED表示未提供OMIM_API_KEY，未发起请求，需配置密钥后重新创建任务，重试不能代替配置。

`service/BiologyService.java` 已封装文献采集协调，主入口为：

```java
biologyService.collectAfterIdentity(target, taskId, resolvedIdentity, cancelled);
```

入口应由工作流线程调用，复用已核验的身份与HGNC/UniProt原始证据，不再查询身份来源。在现有 `sourceExecutor` 中并行提交年度统计和候选检索；检索取得PMID后即可提交详情，不等待年度统计完成。按固定顺序返回共享证据、`pubmed-annual`、`pubmed-search`、`pubmed`；搜索无候选时不执行EFetch，也不虚构详情来源的无命中结果。搜索失败或截断时仍补查已取得PMID，整体保留为 `PARTIAL`。

年度统计和候选检索复用同一检索式：标准符号及最多7个有效、去重后的身份别名，按Title/Abstract匹配。未纳入别名的数量、实际检索词和检索式存入 `metadata.biologyQuery`，不静默截断或允许别名注入检索语法。当前不限物种，也不自动映射同源基因。每个来源任务打印taskId、来源、线程、耗时与状态；拒绝提交、异常、关闭及超时转为明确失败来源，保留其他已完成结果；取消会停止后续提交并尽力中断在途子任务。

候选论文数可配置 `research.biology.max-publications`（默认20，范围1至100），包含排队的采集总预算可配置 `research.biology.collection-budget`（默认PT180S，大于0且不超过5分钟）。此服务只协调已接入的采集：尚未专门系统采集通路、组织、内源配体、表型及家族对照，不调用模型、不写任务状态。ResearchOrchestrator负责后续模型分析与节点状态；`COLLECTED`仅表示当前已接入来源采集完整，不表示第二步报告完成。

第二步的补充工具位于 `tools/BiologyToolCatalog.java` 和 `tools/BiologyToolExecutor.java`，定义位于 `resources/tools/biology-tools.json`。`agents/BiologyAgent.java` 已显式注册工具，执行“模型自主选择工具→执行→回传→继续分析”的有界循环，允许零次调用。`search_pubmed`与`get_pubmed_details`始终可用；`search_biology_sources`默认使用WebSearchClient连接自托管SearXNG，`read_biology_source`默认使用自有WebFetchClient，均不依赖StepSearch密钥或订阅。模型不得调用未提供工具，工具调用上限和总时间预算分别约束；完整日志、缓存和动态引用`biology-tools:N`沿用原机制。

`BiologyAgent.analyze(collected, cancelled)`返回第二章三节：2.1功能与通路、2.2表型及家族对照、2.3年度热度表和解读。年度表由程序根据实际采集行及缺失年份生成，模型只负责解读。模型返回的每节单独校验引用，一节失败仍保留其他有效章节与年度表；模型失败、超时和取消时保留已完成工具证据于`Analysis.toolSources`。提示词位于 `prompts/second_biology/`，Agent总预算默认PT120S（含排队），通过`BIOLOGY_AGENT_BUDGET`配置。

`service/ResearchTrendService.java`对已采集的pubmed-annual快照计算2.3趋势指标：统计窗口末3年与此前3年的年均数量、两个窗口的变化百分比和年均差、窗口末年同比，以及已取得完整年度中的峰值（含并列年份）。服务不访问网络、不调用模型、不修改原始快照。只使用完整、有效且不重复的年度；缺失年份不补零、不向较早年份移动比较窗口、基期为零不计算百分比，累计数使用BigInteger避免溢出。指标仅描述相同检索口径的数量变化，不证明研究质量、发现年份、突破原因或立项时机。

BiologyAgent将结构化指标放入模型输入的researchTrend，并保留在pubmed-annual对应的InputCoverage.statistics，随分析结果持久化和导出；统计引用为pubmed-annual:summary，逐条记录继续沿用原始编号。2.3先展示程序生成的指标表与年度表，再按“趋势判断—文献线索—下一步验证”解读。模型失败时两张表仍保留。模型可用现有工具补查关键年份文献，但不能凭数量变化推断科学突破或用代表摘要声称整个领域方向占比；没有实际摘要则明确缺少的时间窗口或主题证据。

2.3的年度表从统计起始年每5年合并一行，例如2001～2005、2006～2010，末段不足5年按实际范围显示。区间合计只累计完整、有效且不重复的年度；有缺失时显示已取得完整年度的小计、覆盖年数及缺失说明，不把小计冒充完整区间。每组引用仍关联各原始年度记录，逐年数据保留在采集结果中，并继续用于3年比较、同比和峰值计算。合计是年度命中数之和，不是区间去重论文数量。

第二章请求显式设置`response_format.type=json_object`，通过模板参数提供JSON结构示例，遵循[DeepSeek JSON Output说明](https://api-docs.deepseek.com/guides/json_mode/)。解析仅剥离完整JSON代码围栏与BOM，不截取任意大括号片段，重复字段或尾随文档不会静默接受。解析失败可进行最多3次格式修复（`BIOLOGY_AGENT_MAX_FORMAT_RETRIES`，范围0至3）；修复请求不注册工具、不重跑采集，只携带原始响应，并检查恢复出的非空正文确实逐字存在于原响应的原文或JSON转义表示中，防止修复器新增科学内容。合法JSON中的引用错误仍单独判失败，不进入格式修复。整个响应为空、过大、重复键或截断时不尝试拼造缺失正文。全部调用共享Agent原有总预算、队列和取消控制，HTTP/模型错误不额外自动重试。

JSON对象可解析但某节漏字段、null、非字符串或正文为空时，针对该小节单独补生成，每节默认最多3次（`BIOLOGY_AGENT_MAX_SECTION_RETRIES`，范围0至3，0表示关闭）。这与仅修复JSON语法不同：补生成使用`prompts/second_biology/section-recovery.txt`，复用本次精简证据及已经执行工具的模型视图，只允许返回指定小节，并重新校验引用；不重跑采集或执行新工具。已经成功的小节保持原文，即使补生成调用失败、线程池关闭或超过总预算也保留；2.3的指标表和五年分组表继续保留。缺失正文及补生成结果的校验错误可在上限内再试，网络或模型服务错误不额外重试；预算耗尽时可能不足3次。

后端继续验证JSON对象、各节正文、结束原因和引用；不能恢复时保留指标表、年度表、原始采集数据和已返回的工具证据。诊断记录在Analysis.interpretationGuide.modelOutputDiagnostics（总报告汇总后为biology_modelOutputDiagnostics），包括格式修复次数、结果、格式类型、出错行列与字符数，以及initialSections中的字段类型/正文长度、sectionRecovery:2.3等各节补生成次数和状态；不记录响应正文或密钥。前端遇到真实章节失败时，在进度区和结束日志显示具体章节及原因；仅OMIM未成功时显示阶段完成的规则继续保留。

StepSearch采用[官方文档](https://platform.stepfun.com/docs/zh/guides/developer/search-mcp)中的Streamable HTTP端点`https://api.stepfun.com/step_plan/v1/mcp/web_search/mcp`，独立密钥填入本地`.env`的`STEP_SEARCH_API_KEY`（兼容`STEP_API_KEY`）；`.env`已被Git忽略。其余可选配置见`.env.example`。连接时先initialize及tools/list，按实际Schema映射参数；本次实查的web_search支持query、n、category、use_common_search，程序使用research分类。web_fetch只声明url，字符限制在本地模型视图执行并披露。支持JSON和SSE响应，不自动切换其他计费端点或重试业务请求。

StepSearch历史验证先返回HTTP 403、`real_name_required`，账号实名认证完成后搜索返回没有有效Step Plan订阅。失败原因保留为缺口，不自动更换计费端点；这不影响本地网页读取。可用本地模拟MCP与模型测试验证回路；StepSearch真实连通测试须显式设置`-Dresearch.stepsearch.live=true`，会发起一次实际检索及其返回来源的读取。

第二步已接入`ResearchOrchestrator`：共享身份核验后放行biology节点，依次调用BiologyService、BiologyAgent，汇总`Analysis.toolSources`到分支及最终sources，并通过TaskService原子保存任务终态与结果。采集失败不启动本分支模型，模型失败仍保留已采集文献，其他分支继续；不自动重试。取消及关闭阻止后续分析和迟到结果写回。最终章节固定按第1、2、3章排列，共享来源去重，方法说明分别使用identity_、biology_、structure_前缀。前端展示三个节点与第二章小节，沿用数字引用及工具调用对应的实际来源链接，不借用其他调用的链接。

自有网页读取客户端 `client/WebFetchClient.java` 提供 `fetch(url, maxCharacters, cancelled)`，只请求公开域名的静态HTML/XHTML或纯文本，使用Apache异步HTTP传输及jsoup正文提取，不发起StepSearch请求。默认总预算20秒、编码前/解压后响应均不超过2MB、最多3次重定向；支持gzip/deflate与页面字符集。每跳重新校验URL，实际连接使用公网DNS校验器，拒绝内网/本机/非全局地址和混合公网内网DNS结果；直接路由、不携带Cookie或Authorization、不自动重试，保留每跳请求审计。等待期间可检查取消和总预算并取消实际异步请求，关闭Bean时回收连接池和IO线程。

返回来源为`web-fetch`：记录包含标题、请求/最终URL、读取时间、`text`、`fullText`及截断标记。`maxCharacters`为1000至12000，完整已提取静态文本保存在`fullText`，模型只收到`text`和截断说明；采集完整不代表取得动态内容或论文全文。PDF、JSON、二进制、空正文和明显访问验证页面明确失败。配置见`.env.example`中的`WEB_FETCH_*`；读取后端默认`WEB_FETCH_PROVIDER=local`，可显式切回`step-search`。Spring同步HTTP工厂固定JDK，避免新增Apache依赖触发模型请求的底层自动重试。

自有搜索客户端 `client/WebSearchClient.java` 提供 `search(query, maxResults, cancelled)`，通过SearXNG的`GET /search?format=json`取得真实候选；不是让模型生成网址。部署文件在`infra/searxng/`，参考[SearXNG官方容器说明](https://docs.searxng.org/admin/installation-docker.html)及[搜索API](https://docs.searxng.org/dev/search_api.html)，已启用JSON格式。先启动Docker Desktop，再在项目根目录执行：

```powershell
docker compose -f infra/searxng/compose.yaml up -d
docker compose -f infra/searxng/compose.yaml ps
```

本机入口为`http://127.0.0.1:8888`，只监听回环地址；使用独立Compose项目、缓存卷及内存/CPU限制，不占用现有后端8080端口或Redis。镜像默认使用官方latest；更新前可将compose中的image固定为已验证版本或digest。开发配置不用于公网部署。日志用`docker compose -f infra/searxng/compose.yaml logs --tail 50`查看。

`.env.example`新增`WEB_SEARCH_PROVIDER=searxng`、`WEB_SEARCH_ENABLED=true`、`WEB_SEARCH_URL=http://127.0.0.1:8888`、`WEB_SEARCH_TIMEOUT=PT20S`；URL是实例基础地址，程序追加`/search`。后端运行在其他主机时修改URL；搜索和读取可分别显式选择`step-search`，失败不会自动切换。`configured()`仅表示已启用配置，不能保证容器和上游健康。SearXNG聚合外部搜索引擎，网络、验证码和上游限制仍会影响结果。

返回来源为`web-search`：记录包含标题、公开URL、纯文本摘要、原始排名、引擎、读取时间和0-based请求审计索引。`maxResults`为1至10；只取第一页，`total`表示实际选出的候选数量，后端估算命中数另存`approximateBackendTotal`。`complete`仅表示有界候选请求无报告的引擎失败或格式丢失，不代表全网遍历；`selectionTruncated`披露按数量选取。部分引擎失败保留已取得候选并标记未完整，空且失败时返回FAILED，不冒充NO_HITS。HTTP错误、非JSON、响应超过2MB、超时或取消均明确处理，不自动重试。

服务端加入当前标准基因符号，真实HTTP提交到sourceExecutor，结果中的结构化`sourceUrls`授权后续WebFetch读取；缓存只属于本任务。原始SearXNG JSON保存在工具结果metadata.rawResponse中，模型只收到标题、链接及有界摘要等字段；原始JSON与请求审计不进入模型输入。工具回路可继续使用`biology-tools:N`引用实际来源。
