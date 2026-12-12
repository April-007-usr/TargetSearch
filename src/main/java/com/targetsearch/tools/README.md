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

搜索/读取Schema是本项目的稳定门面，并非StepSearch的原生参数Schema。后续连接MCP后先读取tools/list，再将本地参数映射为服务实际支持的字段；无法支持的筛选条件应明确说明，不静默忽略。鉴权、MCP地址和线程池配置只留在服务端，不进入模型参数。
