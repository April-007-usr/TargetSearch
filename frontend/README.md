# TargetSearch：靶点身份与可药性

当前只保留第一步研究 `identity`，并在其后增加 `identity-chapter` 章节撰写调用。输入标准基因名，核验人类 reviewed 身份，采集蛋白档案、可药性与人遗传学证据，返回一个章节。其他研究 Agent、专用工具、提示词和占位报告已经移除。

## 启动

后端工作目录为 `TargetSearch`；Spring Boot 自动读取该目录的 `.env`，使用 Java properties 语法 `KEY=value`。复制 `.env.example` 后填写模型密钥及 Redis 连接；密钥只放服务端。修改后重启后端。

- `AI_CHAT_PROVIDER=none`：演示第一步，不调用外部数据源或模型。
- `AI_CHAT_PROVIDER=deepseek`：真实身份查询与第一步模型工具回路，需要 `DEEPSEEK_API_KEY`。
- Redis 必须单独运行，默认 `localhost:6379`。不可用时明确报错，不回退到内存。

前端在本目录运行：

```powershell
npm.cmd install
npm.cmd run dev
```

默认访问 `http://127.0.0.1:5173`，开发代理把 `/api` 转发给 `http://localhost:8080`。前端 `.env` 只放公开配置：

```dotenv
VITE_USE_MOCK=false
VITE_API_BASE_URL=/api
DEV_SERVER_PORT=5173
API_PROXY_TARGET=http://localhost:8080
DEV_USE_POLLING=true
```

`VITE_USE_MOCK=true` 使用浏览器内的第一步示例；示例和后端演示都明确标为模拟。前端 Node 版本要求见 package.json。生产构建使用 `npm.cmd run build`；生产环境需配置 `/api` 反向代理。

Windows 默认通过轮询检测源码修改，避免开发服务器继续提供旧的报告校验模块；可用 `DEV_USE_POLLING=false` 关闭。修改 Vite 配置后需重启前端服务。如果后端报告接口返回200但页面提示章节不完整，请确认浏览器加载的是当前第一步版本，并刷新页面。

## 当前流程

1. 创建任务并保存任务 ID。
2. UniProt 核验标准基因名、物种、reviewed 状态和唯一编号；失败则停止。
3. 第一步 Agent 多轮调用唯一工具 `researchSource`，查询八个官方来源，按需网页补查。
4. 必查来源都执行过后调用 `finish`，模型生成结构化身份与可药性结果。
5. 校验字段、引用和覆盖度，保存 `identity` 结构化结果及证据。
6. `identity-chapter` 从已保存结果读取已核验身份、分析结论、缺口及按小节限制的证据目录；单独调用模型撰写章节，不绑定任何工具，不重新检索。
7. 校验三个小节、引用范围、事实/推断标记及主要局限；保存撰写结果，组装单章报告返回前端。

页面展示两个外层阶段：身份与可药性、生成第一步报告。界面保留处理中、完成、失败、重新生成、来源详情、过程记录、备注、导出和打印。前端停止等待不等于取消后台任务；后端重启恢复及跨进程任务续跑尚未实现。

## 第一步 Agent 与工具

研究任务 `identity` 只使用 `researchSource`；后置任务 `identity-chapter` 不提供工具。

| action | 用途 |
| --- | --- |
| `manifest` | 查看已核验身份、必查来源、执行状态与缺口 |
| `api` | 查询 `uniprot/hgnc/ensembl/interpro/open_targets/gwas/omim/clinvar`，后端绑定当前靶点并保存证据 |
| `mcp_tools` | 发现可选 MCP 的搜索、读取工具及其真实 inputSchema |
| `search` / `read` | 按远端 schema 提供 arguments；read 还需传入相同的官方 HTTPS 页面 url |
| `finish` | 必查来源全部尝试后结束采集，进入最终 JSON 输出 |

来源分工：UniProt 获取蛋白档案，HGNC 获取标准编号及染色体区带，Ensembl 获取坐标与基因组版本，InterPro 补充家族与结构域，Open Targets 获取可药性分层和按疾病组织的关联评分，GWAS/OMIM/ClinVar 获取人遗传学证据。NCBI E-utilities 入口在当前代码中仅用于 ClinVar。

工具区分 `SUCCESS/NO_HITS/FAILED/NOT_CONFIGURED`，同时报告分页完整性和截断。成功结果在当前任务内缓存，失败可以重试；查询未命中不等于证明没有相关证据。OMIM 缺少密钥时明确标记未配置。

可选后端配置：

```dotenv
OMIM_API_KEY=
WEB_MCP_URL=
WEB_MCP_TOKEN=
WEB_MCP_SEARCH_TOOL=web_search
WEB_MCP_READ_TOOL=web_fetch
WEB_MCP_TIMEOUT=25s
```

MCP 支持 Streamable HTTP、JSON/SSE、会话隔离、初始化和工具发现；远端使用 HTTPS，本机可用 HTTP。仅暴露配置的搜索与读取能力；工具参数以真实 inputSchema 为准。未配置 MCP 时官方 API 仍可执行。该适配不包含 stdio、旧 HTTP+SSE 或自动 OAuth 登录。密钥不传给模型，不放入证据 URL。

## 输出和限制

`IdentityAssessment` 包含 summary、identityHighlights、limitations、coverage、proteinProfile、tractability、humanGenetics。研究结论须关联当前任务中实际提供的 evidenceId。遗传约束单独解释，不能代替疾病因果证据或遗传关联评分；遗传评分必须保留疾病和评分口径。

`IdentityOutputContract` 为提示词和 Java 校验提供一致的长度、数量要求。字段错误会报告具体路径，自动修正一次并复用已有证据。无效引用继续被拒绝。JSON正文不写入普通流程日志。

第一步最多16轮、24次工具调用、8分钟、6000 tokens输出。官方请求固定HTTP/1.1，默认每次30秒，短暂连接异常或408/429/500/502/503/504最多尝试2次，401/403等不盲目重试；尊重Retry-After，要求等待超过10秒时本轮停止。NCBI请求在进程内共享限速。

默认每页20条、最多20页；Open Targets、GWAS、InterPro按后续页继续，ClinVar按retstart分批查询ID并读取每批摘要，达到上限仍保留不完整标记。通过 `IDENTITY_API_TIMEOUT`、`IDENTITY_PAGE_SIZE`、`IDENTITY_MAX_PAGES`、`IDENTITY_MAX_ATTEMPTS`、`IDENTITY_RETRY_DELAY` 配置，示例见后端 `.env.example`。OMIM仍需自行取得有效API密钥并设置 `OMIM_API_KEY`。

完整采集快照保存到Redis。模型视图精简UniProt重复引文元数据，ClinVar保留分类、审核状态、评估日期、疾病及记录编号，并按完整变异记录拆分为最多12,000字符的块，共用原快照证据编号；单条记录过长时仍显式标记截断。ClinVar的genes仅保留当前靶点，同时保留geneCount、multipleGenes和queryGenePresent，防止将跨多个基因的变异分类归因于单一靶点。每个来源模型数据总预算120,000字符，超过时只保留已提供记录的引用资格并标记未读部分。MCP每次最多16KB，截断会标明。

Open Targets 目前读取分型关联分数，未下载全部单条遗传研究；GWAS位置映射不等于因果；ClinVar摘要不替代原始VCV/RCV。完整性、执行成功和科学证据强弱分别评估。报告只覆盖第一步，不形成立项建议。

## 存储与接口

所有任务和证据隔离保存，默认24小时TTL：

| Redis Key | 内容 |
| --- | --- |
| `research:task:<taskId>` | 任务状态、两个阶段及第一步报告 |
| `research:task:<taskId>:agents` | identity 与 identity-chapter 各自的提示词、结果、缺口及时间 |
| `research:task:<taskId>:evidence` | 原始采集快照、来源、查询地址、时间及采集审计 |

Hash字段和TTL原子写入，父任务不存在时拒绝写入。分析失败保留已采集证据。采集审计和搜索摘要不作为报告事实依据。

```http
POST /api/research/tasks
Content-Type: application/json

{"target":"MRGPRX2"}
```

```text
GET /api/research/tasks/{taskId}
GET /api/research/tasks/{taskId}/report
GET /api/research/tasks/{taskId}/agents
GET /api/research/tasks/{taskId}/agents/identity
GET /api/research/tasks/{taskId}/agents/identity-chapter
GET /api/research/tasks/{taskId}/evidence
GET /api/research/tasks/{taskId}/evidence/{evidenceId}
```

创建成功返回202。报告未完成或任务失败时返回409；任务不存在或过期返回404。查询不缓存。报告仅包含id为identity的一个章节，judgments和pipelines保持空数组以兼容页面结构。

日志默认在 `logs/targetsearch.log`。真实模型及数据源使用服务端网络；常规自动化测试使用模型、外部服务和Redis客户端替身。真实Redis集成测试需显式启用；测试通过不等于外部服务已完成实网验证。

## 关键文件

- `service/workflow/LiveResearchWorkflow.java`：身份核验、第一步Agent及报告生成。
- `service/agent/DeepSeekResearchAgent.java`：绑定统一工具，校验结果与引用。
- `service/agent/ResearchTaskCatalog.java`：仅有identity任务配置。
- `Tools/IdentityResearchTools.java`：唯一模型工具。
- `client/IdentityResearchClient.java`：第一步官方数据源。
- `client/WebMcpClient.java`：可选MCP客户端。
- `Prompts/target-identity-system.txt`、`target-identity-user.txt`：第一步提示词。
- `Prompts/Tools/research-source.txt`、`research-source.schema.json`：工具说明和参数。
- `Prompts/json-output-retry.txt`：第一步格式修正。

前端备注仅在当前页面保留，需导出保存；报告关键结论仍需人工核验。

## 章节撰写与展示

配置和模型回路复用现有 DeepSeek，无需额外密钥。研究正常完成后，通常新增一次模型请求；格式或引用未通过时最多定向修正一次，不重复采集。章节撰写失败则任务失败，已经保存的 identity 研究结果和证据仍可通过接口查看，不会将不合格章节标为成功。

提示词为 `src/main/resources/Prompts/identity-chapter-{system,user,retry}.txt`，输出契约由 `IdentityChapterContract` 管理。撰写输入不包含原始大体积 HTTP 快照，只包含已保存分析及必要来源目录。程序检查本小节引用是否存在、是否越界，限制原有推断证据用于事实段落；文字含义及科学结论仍需人工核验。

报告 `chapters[0]` 新增 `sections`、`keyLimitations` 和 `collectionNotes`。每个 section 含 `id/title/paragraphs`，段落含 `text/kind/sourceIds`；固定三节为 profile、tractability、genetics。新报告 bullets 为空，前端按段落呈现；旧报告和演示仍支持 bullets。主要局限直接显示，完整采集缺口折叠展示，正文使用可点击的短来源编号，真实证据 ID 保留在接口和存储中。Markdown 导出同步支持新结构。

重启后端使新调用生效，然后重新创建调研任务；已有成功报告不会自动重新撰写。演示模式仍使用预设示例，不调用模型。

## 官方来源排查

失败诊断区分HTTP状态、请求超时、TLS错误、连接中断、JSON结构/分页或身份异常，不回传远端敏感正文。GWAS支持实际的 `_embedded.associations` 及 `page` 分页结构，并兼容content/results；InterPro的204作为空结果处理。查询失败不会被写成没有证据。

默认测试不访问互联网。显式运行 `mvn -Dresearch.sources.live=true -Dtest=IdentitySourcesLiveTest test` 可测试MRGPRX2的七个公开官方来源，不调用模型或读取密钥；OMIM预期为NOT_CONFIGURED。测试输出分页数量和状态，公开响应保存于 `target/identity-source-probe/`。总数会随数据库更新变化，采集完整不代表科学证据充分或已核验全部原始研究和变异提交。
