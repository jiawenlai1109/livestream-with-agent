# LiveStream 管理端 Agent · P22/P23/P30 与 G2 只读验收

**2026-12-02。** 采用已确认的 Python + LangGraph + 独立 PostgreSQL + Java REST + RabbitMQ。三个开发子 Agent 均使用 `gpt-6.1-terra` medium，P22、P23、P30 并行开发，主会话完成 Java 的结构化人类输入、任务授权、运行轨迹契约、真实组件集成与复核。仅四个业务 Agent，无外部模型调用、审批登记或业务写权限。

## 1. 工作包交付与测试

| 工作包 | 主要实现 | 实际测试结果 |
| --- | --- | --- |
| P22 系统故障诊断 | Java 固定系统快照、DB readiness 与有界积压、本进程 Socket/HTTP 等计数、默认关闭的 180 点采样、房间/场次的聊天接受量；Python 明确局部、时间覆盖与限制 | 2 个 Python + 4 个 Java 通过（包括 MySQL 8.4 真实 V1–V13 后的固定查询）；初次 H2 Mockito 中文路径问题已调整 |
| P23 MQ 与补偿 | Java 发布/消费/补偿列表、有界 trace、孤儿失败、可选被动固定队列指标、单事件预览；Python 分类与唯一结构化重放草稿 | 4 个 Python + 3 个 Java 通过（H2、真实 MySQL 8.4、真实 RabbitMQ 各一）；多候选不预览、不生成草稿，原载荷和用户身份不输出 |
| P30 混合编排和管理工作台 | 单域直达，AUTO 显式 2–3 域 LangGraph 并行 fan-out/join，分域授权、共享预算、错误/部分报告、成功分支持久化复用；Vue 场景预设/高级输入、列表、详情、证据、单位、候选、轮询、人类补充和取消 | 7 个 Python（含真实 PG 2 项）、4 个新增前端测试、2 个 Java 授权/输入测试通过；前端整体类型检查及构建通过 |

详细记录：[P22](agent-service/docs/P22.md)、[P23](agent-service/docs/P23.md)、[P30](agent-service/docs/P30.md)。主会话扩展 C-AG1 到 v1.1.0：19 个 REST 操作、16 个 HTTP 示例、8 类合法事件、5 类非法事件、11 种工具/跨域过滤器、2 个报告样例通过 JSON Schema 2020-12 与 OpenAPI 3.1 标准校验。原业务协议不替换。

## 2. 当前运行架构与跨域流程

```mermaid
flowchart LR
  U[Vue 管理工作台] --> J[Java Task / Grant / Outbox]
  J --> R[RabbitMQ 独立 Agent 控制通道]
  R --> I[Python Inbox / Jobs / PG]
  I --> T[Router]
  T -->|明确单域| S[专业 Agent 直接图]
  T -->|AUTO 显式计划| O[LangGraph Orchestrator]
  T -->|歧义| H[WAITING_INPUT]
  O --> A[AG-BIZ]
  O --> B[AG-ORDER]
  O --> C[AG-SYS]
  O --> D[AG-MQ]
  A --> P[PG 成功分支结果]
  B --> P
  C --> P
  D --> P
  P --> F[分域报告汇聚]
  S --> F
  F --> V[Java 权限核对后返回 UI]
  H --> U
  A -.具名只读 REST.-> J
  B -.具名只读 REST.-> J
  C -.具名只读 REST.-> J
  D -.具名只读 REST.-> J
```

Java 在 V13 单独存储 effective domain/filters，原始任务创建参数不变；结构化人类修改原任务时轮换 grant、递增版本，旧 grant 无权查询。AUTO 未明确时允许工具列表为空。显式跨域 Java 仅授予所选域，Python 每个分支再校验固定工具白名单。真实图使用并行分支，成功分支独立持久化并由 fence 保护，失败分支不掩盖可用证据。仅同任务、同上下文版本/授权指纹/图版本/参数的成功分支可复用；总预算单域默认 12、跨域 30 次/尝试。

## 3. G2 真实隔离端到端验收

运行 actual Spring Boot JAR、FastAPI、Rabbit consumer、LangGraph worker、MySQL 8.4、PostgreSQL 16、RabbitMQ 4.2；全部测试库/数据为临时隔离环境。Flyway 实际验证并应用 13 个迁移。测试脚本 [manual_e2e.py](agent-service/tests/manual_e2e.py) 使用 `AGENT_E2E_G2=YES`；可选 `AGENT_E2E_QUEUE_TELEMETRY=YES` 仅在隔离 Broker 创建两个空测试队列，启用被动指标。未启动旧业务容器，没有发真实业务消息或调用业务写。首次脚本在 DB readiness 后立即登录遇到 401，原因是测试账号的 ApplicationRunner 初始化窗口；有限重试后复验通过。

两轮完整 10/10 场景均通过：默认关闭遥测（较早版本）与最终开启隔离队列遥测。PARTIAL 是预期的证据覆盖状态，不等于测试未通过。

| 场景 | 遥测关闭 | 遥测开启 |
| --- | --- | --- |
| BIZ 指定经营 | SUCCEEDED | SUCCEEDED |
| ORDER 指定订单 | SUCCEEDED | SUCCEEDED |
| AUTO 明确经营条件 | SUCCEEDED | SUCCEEDED |
| AUTO 歧义 | WAITING_INPUT | WAITING_INPUT |
| 提供结构化人工输入，同 taskId 继续 ORDER | SUCCEEDED | SUCCEEDED |
| SYS 当前局部诊断 | PARTIAL | PARTIAL |
| MQ 指定合成 DEAD 事件及草稿 | PARTIAL | SUCCEEDED |
| AUTO ORDER + MQ，两分支并行汇聚 | PARTIAL | SUCCEEDED |
| AUTO BIZ + SYS + MQ，三分支汇聚 | PARTIAL | PARTIAL |
| 取消任务 | CANCELLED | CANCELLED |

真实运行验证：重复 clientRequestId 同一 taskId、异参数冲突 409；匿名内部接口 401；越域查询 403；HOST 无权限 403；跨域 grant 仅含所选域；操作员补充后原创建幂等仍有效、旧 grant 403；Java 所有者检查后返回运行轨迹；P40 执行路由始终 404。实际运行报告、嵌套建议及轨迹再次按契约 schema 验证通过。

合成秒杀订单原状态 PAID、原 `seckill.entitlement.requested` 事件 DEAD（attempts=8）、权益缺失。诊断得到精确单条 OUTBOX_REPLAY suggestion 和 SHA-256 预览指纹；测试结束 Java 业务表再次核对：订单仍 PAID、原事件仍 DEAD/8、权益数量仍为 0。没有登记审批、调用实际 replay 或执行任何补偿。遥测开启时实际两个固定空队列 ready=0、消费者=0，未配置或缺失不冒充零值。

证据：[g2-verification.json](agent-service/docs/g2-verification.json)（两轮真实 E2E 原始结果 SHA256、任务 ID/状态/运行轨迹和队列指标摘要）；本机完整 logs：`.local/agent-p22-p30/e2e-644ee697`、`.local/agent-p22-p30/e2e-afeb3f28`。实际 Java/Python 进程已自动结束。

## 4. 综合回归与基线保护

- Python：`python -m unittest discover -s agent-service/tests -v`，提供专用 PG 与 Rabbit 连接，**33/33 全部通过**。P30 成功分支复用、授权上下文变化、过期 fence 拒绝、并发 barrier均有测试；未验证 OS 强杀或长时间并发。
- Java：`scripts/maven.ps1 -o -pl backend -am test package`，**61 个总计，50 通过、11 条条件测试跳过，0 失败、0 错误，BUILD SUCCESS**。本批新 P22 MySQL、P23 MySQL、P23 Rabbit 三个真实组件 opt-in 测试由子 Agent 分别顺利执行。此前 P10/P11/P20/P21 的真实条件测试沿用历史记录。
- 前端：Vue 类型检查、Vite 生产构建、15/15 测试通过（既有 11 + 新增 4，未做真实浏览器交互自动化）。主会话复验后的工作台在人工控制后按新轨迹持续轮询，避免把过期 WAITING_INPUT 当成最终状态；NEEDS_MANUAL 可申请续权。
- C-AG1 v1.1 标准校验通过；实际 E2E 报告/事件轨迹也校验通过。
- Git HEAD 仍为 `80dc0e353b4250ce79ae5e1ff7cee250e5d132c5`；C-AG0 原 146 文件逐一校验，143 未变化，3 个明确为 P30 前端接入和测试/文档所需的变更：`web/src/App.vue`、`web/package.json`、`web/README.md`。原核心 Java 业务源码未改；只在 Agent 新接入模块扩展，V13 只触及 Agent 控制表。不提交、不覆盖既有未提交业务文件。
- 本轮三个临时容器已核对完整 ID 与 label 后停止、自动删除，原业务容器未启动；Docker Desktop 恢复开始前的关闭状态，Java 测试进程已退出。

## 5. 未验收及下一关口

G2 核心四域只读、显式混合编排和工作台开发已实现并通过上述实测；**不视为生产 G2 所有非功能和完整验收条款已通过**。仍需真实模型及自然语言质量、基于证据有界追加规划（当前仅明确结构化计划）、运行时全任务持久/全局预算、跨版本图迁移与 OS 强杀、正式容量与 DR、完整集群时序与安全日志、对象级权限/系统认领、生产身份/队列 ACL、浏览器端真实交互及相应性能回归。当前系统快照局部、MQ 只测 ready/consumer 无 unacked，不能假装全局已诊断。经营自然日和排行等既有 P20 限制仍保留。

P40 / G3 **未开发、禁止执行**：后续需实现 Java 权威动作记录、不同 ADMIN 审批、预览状态变化/过期、执行端独立身份、事务内复验、幂等和回执复查，再在真实隔离环境通过全部守卫。不能把诊断指纹当作批准、也不能用旧浏览器 replay 通用路径。P50 / G4 与原 AC-10 容量验收不因本批成功而关闭。

面试亮点已补录到 [Agent 工程问题与面试复盘](LiveStream-Agent工程问题与面试复盘.md) 第 08–12 节，包含计数器覆盖、消息可靠性、分支恢复和版本化授权、工作台轮询以及真实测试失败排查。
