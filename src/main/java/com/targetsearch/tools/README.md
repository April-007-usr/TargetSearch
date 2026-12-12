# 第三步的模型工具定义

`ModelToolDefinition`统一表示三个字段：`name`（名称）、`description`（用途与证据边界）、`parameters`（JSON Schema对象）。定义集中放在`src/main/resources/tools/structure-tools.json`，由`StructureToolCatalog`加载和索引；修改资源后重启后端。

| 名称 | 用途 | 后续执行适配 |
| --- | --- | --- |
| search_experimental_structures | 按已核验UniProt检索实验条目 | StructureToolExecutor已绑定RcsbClient |
| get_pdb_details | 获取一个候选PDB的四类详情 | StructureToolExecutor已绑定PdbeClient |
| find_predicted_models | 查询已公开的AlphaFold/ESM候选模型 | 待接对应客户端，不运行新的预测 |
| search_homolog_structures | 以目标实际序列搜索候选同源实验结构 | 待接序列检索，不复用按accession精确匹配的查询来冒充同源检索 |
| search_structure_sources | 联网发现结构相关来源 | 待映射到StepSearch web_search |
| read_structure_source | 读取已发现的结构来源页面 | 待映射到StepSearch web_fetch |

`StructureToolExecutor`现已将RCSB/PDBe绑定成ToolCallback。StructureAgent为每次请求创建独立Session，将这两个工具的名称、描述和参数Schema作为正式tools提供给模型，由Spring AI ToolCallingAdvisor执行“模型决定调用→工具结果回传→模型继续分析”的回路。其余四项尚未接入，仅在toolAvailability.unavailable中列出名称，不作为可调用工具暴露；第一步IdentityAgent不注册这些工具。

完整有效的初始RCSB查询与单条PDBe详情优先复用缓存；需要实际HTTP时提交到sourceExecutor。UniProt参数必须等于本任务身份，PDB必须来自本次已知候选（初始快照或成功取得的新清单），当前两个工具的参数按Schema中必填、未知字段、字符串类型及编号pattern进行校验。拒绝跨靶点参数及任意URL/endpoint参数。将来接入其他参数类型时需扩展校验，不把本次校验器当作通用JSON Schema实现。

默认最多6次工具调用（研究任务之间独立），单次工具等待25秒，结构Agent总预算120秒（包含分析线程排队）；分别配置research.structure-agent.max-tool-calls、tool-timeout、budget，对应STRUCTURE_AGENT_MAX_TOOL_CALLS、STRUCTURE_AGENT_TOOL_TIMEOUT、STRUCTURE_AGENT_BUDGET。限制命中、失败、超时、取消时不自动重试。真正的后续工具调用与HTTP/模型失败重试不同，模型可以在预算内决定下一次查询。

结果以structure-tools:1等编号加入动态引用白名单；原始客户端结果、参数、缓存标记、耗时和审计保存在Analysis.toolSources的唯一structure-tools来源，并在ResearchOrchestrator汇总到sources，使Redis结果与前端引用可追溯。原始rcsb/pdbe编号不重排。工具返回给模型的JSON不包含requests；超过24000字符时保留原始结果，但模型只收到状态和省略说明，该条引用在模型侧不能支持未提供的事实。工具失败导致该工具来源未完整，结构节点保留为PARTIAL；模型失败也保留已完成工具结果。

```java
var definitions = catalog.definitions();              // 六项定义，供目录查看
var selected = catalog.select(List.of(
        StructureToolCatalog.SEARCH_STRUCTURE_SOURCES,
        StructureToolCatalog.READ_STRUCTURE_SOURCE)); // 显式选择某个小节的工具
var functionTools = catalog.functionTools(List.of(
        StructureToolCatalog.SEARCH_STRUCTURE_SOURCES));
var springDefinition = selected.get(0).toSpringAiDefinition();
// functionTools是[{"type":"function","function":{"name":...,"description":...,"parameters":...}}]
// springDefinition后续还要绑定真实ToolCallback，不能单凭元数据执行。
```

生产绑定入口见StructureAgent.callModel及StructureToolExecutor.open/session.callbacks。每次回路单独配置调用上限和异常处理，禁止从全局工具解析器回退到本节没有提供的工具；不会把工具注册成所有Agent都能解析的全局Bean。

Schema中的必填、类型、格式、范围属于参数契约。目录启动时仅检查顶层结构、必填字段引用及名称唯一性，不是完整JSON Schema校验器。实际调用时仍需校验参数、绑定当前任务身份、检查PDB候选来源、读取真实序列、限制网络请求及记录审计；JSON Schema自身不能完成身份核验或URL来源核验。

`provider`中的alphafold/esm是本项目计划支持的来源枚举，不代表已经接通或保证命中。未来启用时应按实际可用适配器收窄枚举，再向模型提供定义。公开Atlas候选需核验序列映射，不能直接当作本靶点模型。

## 第二步的工具定义与执行器

`BiologyToolCatalog`读取`src/main/resources/tools/biology-tools.json`，同样复用`ModelToolDefinition`的name、description、parameters格式。`BiologyToolExecutor`提供以下已实现回调，不注册成全局ToolCallback Bean；搜索与读取分别配置：

| 名称 | 参数 | 执行与证据边界 |
| --- | --- | --- |
| search_pubmed | query：0至150字符的附加PubMed检索条件；maxResults：可选整数1至50，默认20 | 服务端固定加入当前已核验靶点的标准符号及有界别名。空query复用初始检索范围；括号、字段方括号和双引号须平衡。不提供任意URL、端点或身份参数。返回候选PMID和总命中数，不是摘要或引用次数。 |
| get_pubmed_details | pmids：1至10个不同的PMID字符串 | 只接受初始采集或本次工具实际取得的候选编号。优先复用已取得的完整单篇XML记录，混合请求只查询缺少的编号，结果保持请求顺序。 |
| search_biology_sources | query：1至300字符；maxResults：可选整数1至10，默认5 | 服务端加入当前标准基因符号，默认通过WebSearchClient连接自托管SearXNG取得首屏候选；也可显式配置StepSearch，不自动切换；不把搜索摘要当全文。 |
| read_biology_source | url：本次已知公开来源；maxCharacters：1000至12000，默认8000 | 默认通过WebFetchClient读取静态HTML或纯文本，不依赖StepSearch订阅；仅接受本任务结构化搜索结果URL或已采集数据库记录链接，拒绝未知、带凭据或内部地址；明确披露截断及未执行JavaScript。 |

会话入口为`biologyTools.open(taskId, identity, sources, cancelled)`。`callbacks()`由BiologyAgent显式注册；`availability()`告知自主选择模式、调用上限、搜索与读取后端及已知来源URL。默认搜索使用SearXNG，本地读取使用WebFetch，均不依赖StepSearch。搜索通过`research.web-search.provider`（searxng或step-search）、读取通过`research.web-fetch.provider`（local或step-search）明确选择，不静默切换；各后端可独立禁用，所选后端禁用或缺配置时工具进入unavailable。SearXNG启用不代表实际健康，连接失败作为工具失败回传。不调用工具时`summary()`计数为0、`evidence()`为空。年度统计仍由BiologyService固定执行。专门的通路/表达数据库客户端和论文全文服务仍未接通，网页只作补充。

补充query以`(当前靶点检索式) AND (附加条件)`组合；校验类型、数值/数组范围、重复PMID、未知字段和表达式边界，不把此校验器视为通用JSON Schema实现。候选相关性、物种和别名歧义仍需科学核验。只复用相同检索式和相关性排序的候选前缀；候选超过采集上限时保留官方total，完整性不改为true。单篇缓存复用已实际完整解析的XML记录，原来源其他记录失败不抹掉这些成功记录；审计中的缓存请求不代表新发起HTTP。

每个会话默认最多6次调用（允许零次），单次等待25秒且包含采集池排队时间，可通过`research.biology-agent.max-tool-calls`和`tool-timeout`配置，对应环境变量`BIOLOGY_AGENT_MAX_TOOL_CALLS`、`BIOLOGY_AGENT_TOOL_TIMEOUT`。真实PubMed调用提交到现有sourceExecutor，模型回调须运行在其他执行池；校验失败、饱和、关闭、超时及取消均有成对日志，日志不输出模型参数正文、原始响应或异常正文。工具整体及模型不自动重跑；PubMed客户端对单个临时HTTP失败最多重试3次（首次加重试共4次），遵守退避、Retry-After和来源预算，工具外层25秒/Agent总预算仍可提前终止，所有尝试进入同一次工具结果的请求审计。后续模型主动补查仍计入工具调用次数。

`evidence()`返回唯一`biology-tools`来源，一条记录代表一次已形成结果的工具调用，引用为`biology-tools:N`；`references(initialIds)`合并动态白名单，`coverage()`披露模型输入限制，`summary()`区分尝试数、结果数和整次缓存命中数。原始结构化结果、单篇XML及查询审计保留在逐次记录的result中；单次result.records.requestIndex为指向该次result.requests的0-based索引，父层requestStartIndex为指向汇总requests的1-based索引。混合缓存的审计已按实际返回行重映射。

模型收到的副本去掉requests、搜索原始分页及rawResponse、远端原始Schema、单篇rawXml及网页fullText。本地网页只提供text并保留textTruncated，完整提取文本及每跳审计保存在工具证据中；超过24000字符时整次结果降为状态说明，原始证据保留。省略结果不能支持未提供的科学事实。BiologyAgent已注册回调、设置PT120S总预算并逐节校验引用，将session.evidence()放入Analysis.toolSources；ResearchOrchestrator已将第二步作为独立分支接入，汇总工具来源、章节与状态，通过TaskService保存结果。

StepSearchClient每次调用先协商MCP版本并读取远端tools/list，按实际Schema映射query、n、research分类及url；未知必填参数会明确失败，不猜测调用。默认官方端点及独立密钥配置见根README/.env.example，凭据只进入请求头，不写入模型输入、审计或日志。支持JSON与SSE响应、单次响应2MB上限、可中断等待和总请求超时；不自动重试或切换端点。实际服务的real_name_required会转为明确采集缺口，同一会话后续网页请求不再访问网络，其他工具仍可使用。非结构化搜索文字不建立URL授权，只有结构化sourceUrls及已采集记录链接可用于后续读取。

第三步的搜索/读取Schema仍是待绑定的本地门面，并非StepSearch原生Schema；第二步已通过StepSearchClient读取tools/list后映射实际支持的字段。无法支持的筛选条件应明确说明，不静默忽略。鉴权、MCP地址和线程池配置只留在服务端，不进入模型参数。
