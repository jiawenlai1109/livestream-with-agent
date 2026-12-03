# 订单诊断会话

在 Agent 工作台打开自己的单笔订单任务，选择继续追问。会话显示本次讨论绑定的订单类型和订单号。输入「刚才那笔现在到账了吗？」即可重新查询同一笔订单。历史中的每一轮都能打开对应任务及报告，从任一关联任务再次进入时会恢复会话。

礼物、充值和秒杀订单均可建立会话。Java 从起始任务的当前有效条件中取得 `orderId` 或 `orderIds` 中唯一的订单，也支持从包含单笔订单查询的显式跨域任务开始。每次追问都会生成一个新的 ORDER 任务并签发独立的查询授权，以便核对订单的最新状态。提交后先显示任务已受理，诊断报告随该轮任务单独更新。

## 持久化与查询范围

Java MySQL 保存会话所有者、起始任务、固定订单范围和历史任务关联。会话仅对所有者可见。使用同一请求标识重发原问题时返回原任务，复用标识提交不同问题时返回冲突。历史按轮次展示，每页最多 20 条。

关联任务的订单范围受到 Java 校验。更换关联任务的领域或过滤条件时，接口返回 `409 CONVERSATION_SCOPE_LOCKED`。关联任务的订单查询参数也必须匹配会话绑定的订单。要追问另一笔订单，可以从其诊断任务开启另一个会话。

LangGraph 检查点、补查预算和运行轨迹按各轮任务独立保存。模型只接收该轮任务允许发送的脱敏证据和补查候选。对话问题和历史报告保留在业务会话及对应任务中供有权人员查看。 [API 契约](../../contracts/agent-v1/README.md)

## 回归验证

使用专用本地 MySQL、PostgreSQL 和 RabbitMQ 验证并发开启会话、重复追问、新旧授权隔离、跨账号访问和范围锁定。浏览器流程变更一笔合成订单的权益状态，再提交追问，核对新报告和原报告分别显示各自的查询结果。测试沿用本地浏览器与隔离服务依赖，测试报告和截图保存在忽略提交的 `.local/agent-conversation/` 目录。

```powershell
$java = Join-Path (Get-Content -LiteralPath '.local/jdk-home.txt' -TotalCount 1) 'bin/java.exe'
& .local/agent-c-ag0/venv/Scripts/python.exe agent-service/tests/manual_conversation_e2e.py backend/target/backend-0.0.1-SNAPSHOT.jar $java
```

