当前已实现单次 DeepSeek 同步调用，启动和接口说明见 frontend/README.md。下文七步流程是后续规划。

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