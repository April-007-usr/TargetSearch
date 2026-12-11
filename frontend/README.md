# TargetSearch 前端与单次 Agent 调用

当前实现：前端提交靶点 → Controller → ResearchService → TargetIdentityAgent → Spring AI ChatClient → DeepSeek → 页面显示文本回答。

没有接入后台任务、Redis 存储、数据库工具或联网检索。请求标识仅用于关联日志，不提供任务查询。

## 启动

后端以 TargetSearch 为工作目录，在 IDE 运行 TargetSearchApplication（Java 17）。复制根目录 .env.example 为 .env，填入 DEEPSEEK_API_KEY，并确认 DEEPSEEK_BASE_URL、DEEPSEEK_MODEL 可用。已有 .env 无需覆盖。修改配置后重启后端。

前端在 frontend 目录运行 npm.cmd install、npm.cmd run dev，访问 http://127.0.0.1:5173。

前端 .env 设置 VITE_USE_MOCK=false、VITE_API_BASE_URL=/api。开发服务器将 /api 转发到 http://localhost:8080。VITE_USE_MOCK=true 仍是原有前端示例，不会调用模型。生产部署需要配置 /api 反向代理。

## 当前接口

POST /api/research/tasks

请求：{"target":"MRGPRX2"}

同步完成后返回 HTTP 200：requestId、target、status=COMPLETED、answer、elapsedMs、message。

输入非法返回400；模型请求失败返回502；模型请求超时返回504。失败响应包含面向用户的message，不返回远端错误正文。没有自动重试。停止前端等待不保证后端模型请求终止。

后端连接超时10秒，读取超时90秒；前端等待120秒。这些是连接/读取等待限制，不是整个调用的严格总时限。Spring AI 2.1.0 的 spring.ai.retry.max-attempts=0 表示首次调用之后不重试。

## 文件

- controller/ResearchTaskController.java：输入校验、HTTP 接口和错误响应。
- service/ResearchService.java：请求 ID、单次 Agent 编排、耗时和失败处理。
- agents/TargetIdentityAgent.java：加载提示词，执行 ChatClient.prompt().user().call().content()。
- src/main/resources/prompts/first_targetIndentity/{system,user}.txt：系统和用户提示词。
- frontend/src/services/research.js：单次 POST，不轮询。
- frontend/src/composables/useResearch.js：等待、成功与失败状态。
- frontend/src/App.vue：显示模型回答、请求 ID 和耗时；文本直接渲染，不执行模型返回的 HTML。

模型回答仅基于已有知识，未核验数据库，不是带来源的研究报告。

## 验证

ResearchCallIntegrationTest 使用本地 HTTP 服务替代 DeepSeek，覆盖真实 Spring AI 请求/响应、输入校验、错误不重试和读取超时，不使用真实密钥。

前端构建：npm.cmd run build。
