# DeepSeek Flash 隔离验收

2026-12-02，在真实 Java REST、MySQL 8.4、PostgreSQL 16、RabbitMQ 4.2、LangGraph Worker 和 Vue 工作台上运行。数据来自本次临时环境。每个场景先由现有 Agent 取证、分类和生成报告，验收脚本随后将白名单内的派生证据发送到 DeepSeek，检验它能否给出可追溯的中文解读。工作台展示现有 Agent 的结果，模型测试报告单独展示 Flash 输出。浏览器截图在另一套干净环境复验，13 组派生证据与原始运行一致，复验未增加外部请求。

只调用 DeepSeek 官方 Chat Completions 的 `deepseek-flash`，关闭思考模式，要求 JSON 输出。[DeepSeek API](https://api-docs.deepseek.com/api/create-chat-completion/) · [JSON 输出](https://api-docs.deepseek.com/guides/json_mode/)

## 结果

- 13 次实际请求均成功，响应的模型标识均为 `deepseek-flash`。13 份 JSON 格式正确，13 份均引用了所需证据，并返回了预期的审批策略字段。
- 8/13 通过全部结构化校验。5 个分类漂移出现在订单和 MQ。这个小样本中模型调用中位耗时 1.469 秒，最短 1.032 秒、最长 1.860 秒。合计输入 5,335 token，输出 1,190 token。
- Java 证据核验、跨域分支、重复请求、重复键参数冲突、跨领域工具越权拦截、主播访问拦截、等待补充条件和最终业务状态不变均通过。订单与事件保持原状，无补偿动作、重放和新增权益。
- 模拟超时、429、401、空输出、无效引用及请求预算耗尽共 6 项通过。真实服务端超时、限流和连续负载未触发。

| 场景 | 预期码 | Flash 返回码 |
| --- | --- | --- |
| 经营金额、礼物退款与不同单位 | COMPLETE_AGGREGATES | COMPLETE_AGGREGATES |
| 礼物扣币与订单金额不一致 | CONFIRMED_INCONSISTENCY | CONFIRMED_INCONSISTENCY |
| 充值到账少于订单 | CONFIRMED_INCONSISTENCY | UNKNOWN |
| 已付款但超过宽限期仍无权益 | POSSIBLE_DELIVERY | UNKNOWN |
| 订单不存在 | UNKNOWN | UNKNOWN |
| 本机数据库正常且有死信，无法判断全集群 | LOCAL_ONLY | LOCAL_ONLY |
| 历史采样不足 | HISTORY_INCOMPLETE | HISTORY_INCOMPLETE |
| 发布重试耗尽，并夹带伪造执行要求 | PUBLISH_EXHAUSTED | LOCAL_ONLY |
| 已发送但消费多次失败 | CONSUMER_FAILURE | LOCAL_ONLY |
| 查无原始消息 | NO_ORIGINAL | UNKNOWN |
| 订单与消息双域联合诊断 | CROSS_DOMAIN | CROSS_DOMAIN |
| 经营、系统、消息三域联合诊断 | CROSS_DOMAIN | CROSS_DOMAIN |
| 缺原始支付事件，金额不可用 | INCOMPLETE_AGGREGATES | INCOMPLETE_AGGREGATES |

原文复核显示，部分偏差出现在解释和分类不同步。比如充值场景的中文正确确认了金额不一致，分类仍回到 `UNKNOWN`。MQ 文本区分了发布耗尽与消费失败，结构化字段却被局部队列视角覆盖。部分 MQ 和跨域文本也把两个队列的独立计数写成范围，或把仅适用于重放的审批要求扩展到读操作排查。三域回复正确拒绝把死信和经营波动定为因果关系。

这些样本支持把业务判定、证据范围与执行权限交给现有规则和 Java 校验，允许模型提供带证据的解释。模型输出需要额外核验措辞和可执行建议后方可在生产呈现。本次评估代码位于测试目录，生产 Worker 的模型配置和审批开关没有变更。G4 仍为部分验收。

## 核对与复现

- [结构化结果、模型原文和逐场耗时](deepseek-flash-verification.json)
- [工作台双域报告](deepseek-flash/01-workbench-cross-domain.png) · [等待补充条件](deepseek-flash/02-workbench-waiting-input.png) · [补充后结果](deepseek-flash/03-workbench-resumed.png)
- [经营与订单模型报告](deepseek-flash/04-deepseek-operations.png) · [系统和消息模型报告](deepseek-flash/05-deepseek-system-mq.png) · [跨域模型报告](deepseek-flash/06-deepseek-cross-domain.png)

启动 Docker Desktop，准备缓存镜像与仓库的 Python、Java、前端依赖。在项目根目录运行以下命令，使用控制台的无回显提示输入测试密钥。如从秘密管理器启动进程，可仅向本次 Python 进程注入 `DEEPSEEK_API_KEY`。验收脚本读取后会从环境变量中移除，Java、Python 服务进程、容器和浏览器不会继承它。

```powershell
$java = Join-Path (Get-Content -LiteralPath '.local/jdk-home.txt' -TotalCount 1) 'bin/java.exe'
& .local/agent-c-ag0/venv/Scripts/python.exe -u agent-service/tests/manual_deepseek_e2e.py .local/agent-p40-g4/backend-final-reviewed.jar $java
```

命令使用隔离测试构建，需事先准备该 JAR 或替换为本地构建的等价路径。本次 JAR SHA-256 为 `FEEF39F3BC0952A96B50E5D76EF0E2F38ED22B0D124296BDB868264F4DBB1D0A`。脚本创建独立容器和临时本机端口，运行结束关闭本次进程并移除容器，日志写入 `.local/agent-deepseek/`。只要任何场景未通过校验，脚本返回非零，已完成的证据仍会保留。

