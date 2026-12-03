# LiveStream 管理端 Agent · 项目基线与 Java 能力确认

> **编号** B-AG0 · **日期** 2026-12-01 · **结论** 基线已确认（固定工作目录快照，不是新 Git commit）  
> **已确认方案** REST API；本阶段不开发 MCP。四个业务 Agent、单域直路/跨域 Orchestrator、业务影响动作人工审批三项约束不变。

## 1. 版本与可复现性

| 项目 | 核查结果 |
| --- | --- |
| Git | main，HEAD `80dc0e353b4250ce79ae5e1ff7cee250e5d132c5`；原工作目录 29 个已跟踪改动、53 个未跟踪文件（其中 4 个是上轮 Agent 设计文档），82 条状态，暂存区未变。 |
| 实际开发基线 | 现行 v1.04、M4 补偿/运营源码与最新 P50/V11 工作目录。干净 HEAD 不含全部未跟踪的 M3/M4 文件，不可直接创建新工作树后假定功能齐全。 |
| 构建 | 根 POM JDK 25、Spring Boot 4.1.3，backend 为模块化单体；MVC、JDBC、AMQP、Redis、Flyway；Vue 3 前端。 |
| 指纹 | 146 个既有文件 SHA-256 与 Git 状态保存在 [基线清单](experiments/agent-c-ag0/baseline-manifest.json)，包含未提交源码；原负责人未授权提交，故只固定当前快照、不 stage、commit、checkout 或覆盖。 |
| 实际后端回归 | `scripts/maven.ps1 -o -pl backend -am test`；JDK 25、H2 内存库，44 项统计：39 通过、5 个真实组件条件测试跳过、0 失败、0 错误；BUILD SUCCESS。主动关闭真实组件测试入口，未调用真实业务 API。 |

现有项目已记录 M4 真实组件联调与 P50 对账，但正式 AC-10 容量验收仍未达成；本次 H2 回归不冒充独立真实组件复验。证据入口：[项目交接](LiveStream-项目交接与后续计划.md)、[原工程记录](LiveStream-工程问题与项目讲解.md)、[M4 契约](contracts/m4.md)。

## 2. 已有能力与 Agent REST 缺口

| Agent / 公共能力 | 已有可复用 Java 能力（代码是工作目录事实） | C-AG1 / 后续需要补齐 |
| --- | --- | --- |
| AG-BIZ 经营分析 | V3/V5/V6/V7 交易、退款、收益、预占等表；[Trade.java](backend/src/main/java/cn/livestream/Trade.java)；[运营指标](backend/src/main/java/cn/livestream/LoadMetrics.java)。 | 具名平台聚合/排行榜、指标口径、数据覆盖和时间窗口；禁止模型任意 SQL。 |
| AG-ORDER 订单诊断 | `GET /api/v1/ops/orders/{kind}/{id}` 支持 gift/recharge/seckill，[OperationsApi.java](backend/src/main/java/cn/livestream/OperationsApi.java) L91–112；[Seckill.java](backend/src/main/java/cn/livestream/Seckill.java) 订单/权益。 | 受限异常列表、关联支付/流水/预占/权益/事件证据，对象级权限和脱敏稳定 DTO。 |
| AG-SYS 系统诊断 | `GET /api/v1/health/ready`、`/ops/alerts`、`/ops/load-metrics`、`/ops/chat-metrics`；[LoadMetrics.java](backend/src/main/java/cn/livestream/LoadMetrics.java) L73–107，[ChatAcceptanceMeter.java](backend/src/main/java/cn/livestream/ChatAcceptanceMeter.java)。 | 按节点保留时间序列、受限日志，明确缺失与计数重置。当前快照不能代表任意历史 P95、CPU/调用链。 |
| AG-MQ 消息补偿 | `GET /api/v1/ops/reliability/{kind}`、`/ops/alerts`；[DeliveryRecovery.java](backend/src/main/java/cn/livestream/DeliveryRecovery.java) L95–120；V2/V7 Outbox、inbox、失败和补偿。 | 单事件证据、队列只读指标、预览及固定动作候选。既有管理重放 POST 不是 Agent 直接调用工具，需审批/动作回执网关。 |
| 身份和审批 | [Api.java](backend/src/main/java/cn/livestream/Api.java) L100–136、178–180、280–321；现有 Cookie/Origin、OPERATOR/ADMIN；[GiftRefundService.java](backend/src/main/java/cn/livestream/GiftRefundService.java) 独立退款审批。 | Agent 间专用服务身份、任务授权/范围及撤销、候选/独立 ADMIN 审批、同一 actionId 执行回执。保留原人工运营入口。 |
| 异步可靠性 | [MessagingConfiguration.java](backend/src/main/java/cn/livestream/outbox/MessagingConfiguration.java)、[OutboxConsumer.java](backend/src/main/java/cn/livestream/outbox/OutboxConsumer.java)、[OutboxRelay.java](backend/src/main/java/cn/livestream/outbox/OutboxRelay.java)：`livestream.events`、`livestream.m2`、`livestream.m2.failed`，原 ID、发布确认、手动 ACK、事务去重。 | 独立 Agent 控制 exchange/queue/Outbox & Inbox，异常仅触发诊断；不新增既有业务 exchange 绑定、不消费原业务队列。 |

现有 `/ops/reconciliation/run` 会更新差异记录，`/ops/outbox/{id}/replay` 会改变事件状态；均不能按只读暴露。秒杀权益重放的未来白名单为 `seckill.entitlement.requested`，`Seckill.grant` 检查 PAID 且按订单唯一；真正的 Agent action 事务与权限仍待开发和验收。

## 3. 开发交接与边界

- 框架 PoC 可使用合成数据与假 Java REST，不依赖原业务修改、真实模型、真实业务数据库或生产消息队列。
- C-AG1 冻结公共 Python Agent 输入/输出、REST DTO、任务授权、审批与消息 schema 后，Python Runtime、Java 接入、四个域、Orchestrator 和 Vue 可以基于 mock 并行开发。真实联调仍需基础设施及四域齐备。
- 若要新分支并行开发，先由项目主责决定如何保留当前未提交成果；以本报告记录的快照为阅读基线，不静默从干净 HEAD 派工。Java 新 Flyway 编号在现有 V11 之后独立协调；Python 存储独立。
- B-AG0 完成后进入 C-AG0，仅开展隔离框架/恢复技术实验；不会执行 C-AG1 或核心业务开发。
