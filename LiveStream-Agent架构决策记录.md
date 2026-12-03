# LiveStream 管理端 Agent 架构决策记录

> **编号** ADR-AG-001 ～ 005 · **版本** v0.1 · **日期** 2026-12-01  
> **状态** 建议采用，待 C-AG0 技术验证与项目评审；四个 Agent、混合组织、业务影响动作必须人工审批为已确认约束。  
> **基线** 现行 Web 需求 v1.04；Git 分支 main，HEAD `80dc0e3`，以当前工作目录实际文件为准。本文是独立扩展设计，不覆盖原需求、契约或开发计划。

## 1. 推荐结论

采用 **Python 独立 Agent 服务 + LangGraph StateGraph + 既有 Java Spring Boot 模块化单体**。四个专业 Agent 作为可独立调用的图/子图，一套轻量的确定性 Orchestrator 只编排跨域任务。FastAPI 提供内部控制面；RabbitMQ 用于低频任务/异常事件触发；PostgreSQL 建议仅存 Agent 工作流状态和任务数据，现有 MySQL 仍是直播业务、授权、审批和执行结果的权威库。

| 决策编号 | 建议选择 | 核心原因 |
| --- | --- | --- |
| ADR-AG-001 | 独立 Python Agent 服务；Java 保持业务权威 | 避免把模型推理、外部模型故障、工具循环与交易、高并发长连接混在同一运行池。Java 不改为微服务，也不迁移账务。 |
| ADR-AG-002 | LangGraph 低层 StateGraph，单 Agent 与 Orchestrator 共用 Runtime | 显式控制路由、并行分析、状态收敛、暂停和恢复；无需每个任务都经理式多 Agent 对话。 |
| ADR-AG-003 | Agent 状态独立 PostgreSQL；开发单实例可以 SQLite | 上游提供的持久化实现与并发任务更匹配；不自行实现第一版 MySQL checkpointer，也不将现有 Redis 缓存当持久状态。 |
| ADR-AG-004 | Java 权威审批、受控动作执行；Python 只提出方案/恢复流程 | 不信任模型输出或框架内存中的批准标记。Java 最终验证身份、原动作、目标、当前状态、时效和幂等。 |
| ADR-AG-005 | 独立 Agent 事件交换机、队列、入箱；复用 RabbitMQ 和业务查询 | 不消费、重放或确认生产业务队列的消息，不改变已有业务投递判定；事件只触发诊断，不意味着批准执行。 |

详细职责见[需求规格](LiveStream-Agent第一阶段需求规格说明书.md)、[整体架构与关键流程](LiveStream-Agent整体架构与关键流程图.md)以及[分阶段实施计划](LiveStream-Agent分阶段实施计划.md)。

## 2. 仓库证据与待补齐能力

### 2.1 实际基线

2026-12-01 只读检查：Git 分支 `main`，完整 HEAD `80dc0e353b4250ce79ae5e1ff7cee250e5d132c5`，暂存区无变更；工作区已有 **29 个已跟踪改动、49 个未跟踪文件**。交接记载 M4 已联调、P50 已交付双实例压测与对账，但正式独立压测机 AC-10 容量验收未完成。不能把工作目录中的未跟踪 M3/M4 代码视为已提交或已上线；从干净 HEAD 新开工作树也不会自动带到这些文件。此次没有运行应用、数据库、MQ、压测或原项目测试，既有验收结论来自项目记录。

| 证据 | 当前文件与可复核事实 | 对 Agent 架构的约束 |
| --- | --- | --- |
| E01 | [项目交接与后续计划](LiveStream-项目交接与后续计划.md) 第 3～17、48～64 行；[开发计划](LiveStream-开发计划与分工.md) 第 1、4 节；[工程记录](LiveStream-工程问题与项目讲解.md) AC-10 与第 39～40 项。 | 以当前 v1.04/M4 工作目录为输入；不宣称正式容量已经达标；新增工作包先契约再实现，容量验收独立保留。 |
| E02 | [根 POM](pom.xml) 第 4～21 行：JDK 25、Spring Boot 4.1.3、单 backend Maven 模块；[backend POM](backend/pom.xml) 第 3～15 行含 MVC、WebSocket、JDBC、AMQP、Redis、crypto、Flyway；[web/package.json](web/package.json) Vue 3.5.46、TypeScript、Vite；[根 README](README.md) 有项目内构建隔离。 | 不引入第二个 Java 业务服务；Python 单独锁依赖，不改根 POM；现有 Vue 运营入口可扩展。POM 未见 AI 框架或 Actuator 依赖。 |
| E03 | [运营契约](contracts/m4.md) 与 [OperationsApi.java](backend/src/main/java/cn/livestream/OperationsApi.java) 第 29～147 行已有 readiness、告警、可靠性分页、单订单查询、重放、差异认领和退款流转。 [OperationsPanel.vue](web/src/OperationsPanel.vue) 第 108～146 行已有运营界面。 | 优先复用 Java 内部查询和业务服务，但现有浏览器 API 并非 Agent 专用工具契约。尚缺订单批查、历史关联证据、经营指标、机机认证及统一审批网关。 |
| E04 | [Api.java](backend/src/main/java/cn/livestream/Api.java) 第 100～136、178～180、280～321 行采用 MySQL 会话摘要、Cookie、同源写检查和 OPERATOR/ADMIN 角色判断；[GiftRefundService.java](backend/src/main/java/cn/livestream/GiftRefundService.java) 第 20～89 行限制退款审批为 ADMIN 且申请与批准人不同；[OperationsAudit.java](backend/src/main/java/cn/livestream/OperationsAudit.java) 第 18～28 行写 ops_audit。 | 保留原认证和 M4 退款分权；新增专门服务身份、任务授权、Agent 审批/动作记录。不能把浏览器 Cookie 或广权限运营账号给 Python/模型。 |
| E05 | [MessagingConfiguration.java](backend/src/main/java/cn/livestream/outbox/MessagingConfiguration.java) 第 17～94 行：topic `livestream.events`、业务队列 `livestream.m2`、死信 `livestream.m2.failed`、五类路由、mandatory/confirm、手动 ACK。 [OutboxRelay.java](backend/src/main/java/cn/livestream/outbox/OutboxRelay.java) 第 65～160 行为租约与发布确认；[OutboxConsumer.java](backend/src/main/java/cn/livestream/outbox/OutboxConsumer.java) 第 36～115 行为原事件去重、唯一处理器与提交后 ACK。 | 不与业务消费者竞争同一消息，也不能让 Agent 的新绑定掩盖原业务无路由。复用已有 RabbitMQ 服务，但定义独立 Agent 交换机/队列以及显式异常信号。 |
| E06 | [DeliveryRecovery.java](backend/src/main/java/cn/livestream/DeliveryRecovery.java) 第 35～93、95～120 行扫描缺少确认和原事件重放；[Reconciliation.java](backend/src/main/java/cn/livestream/Reconciliation.java) 第 17～96 行检查钱包、支付、库存、收益并更新差异。 [Seckill.java](backend/src/main/java/cn/livestream/Seckill.java) 第 127～163、471～484 行发出权益事件且仅对已支付单发放、按订单去重。 | Agent 不重复实现恢复或资金规则；先验证 `seckill.entitlement.requested` 单事件审批后重放是可控、可核对的闭环。立即运行对账虽名称像查询，实际上写差异状态，不能当只读工具。 |
| E07 | [LoadMetrics.java](backend/src/main/java/cn/livestream/LoadMetrics.java) 第 22～54、73～107 行已有交易响应码、WebSocket、Outbox 待投递/最旧时长、死信、补偿、对账、库存快照；[ChatAcceptanceMeter.java](backend/src/main/java/cn/livestream/ChatAcceptanceMeter.java) 第 11～18、62～76 行为节点内 30 分钟接受量并标记完整度。 | 可立即设计有限系统诊断；当前指标不能支持任意历史时段 P95、CPU 或调用链诊断；缺失值必须显式报告，不能伪造监控结果。 |
| E08 | [V2](backend/src/main/resources/db/migration/V2__outbox.sql)、[V3](backend/src/main/resources/db/migration/V3__trade.sql)、[V5](backend/src/main/resources/db/migration/V5__campaign_reservations.sql)、[V6](backend/src/main/resources/db/migration/V6__seckill_orders.sql)、[V7](backend/src/main/resources/db/migration/V7__operations.sql) 同时存在真实桌面工作区；迁移已至 [V11](backend/src/main/resources/db/migration/V11__enforce_unique_active_live_session.sql)。 | 有交易、支付、账本、库存、事件、差异和审计原始记录；可开发指标与诊断查询。新 Java 迁移编号由主责协调，不抢占现有编号。 |
| E09 | [infra Compose](infra/compose.yaml) MySQL 8.4、SRS 6；另有 [RabbitMQ Compose](infra/compose.rabbitmq.yaml) RabbitMQ 4.2 management、[Redis Compose](infra/compose.redis.yaml) Redis 7.4；[需求规格第 4 节](LiveStream-需求规格说明书.md#4-架构基线) 仅规划 Prometheus/Grafana 或同类。检查的项目文件中无独立 Python Agent 服务、PostgreSQL、监控/日志/链路栈部署配置。 | Agent 与新仪表均属待建能力，不把历史需求里的候选组件当现成服务；本机 Python 3.12.7 可作为验证起点，依赖未安装、兼容性未运行。 |

[后端 README](backend/README.md) 开头还写着单节点/进程内会话；与 M4、最新交接和实际 `account_sessions` 实现存在时间差。设计对这一点采用最新代码和 M4 契约，不覆盖旧文档。[软件需求规格](LiveStream-需求规格说明书.md) 明确版本化、archive 完整快照与 FR/AC 编号，[开发计划](LiveStream-开发计划与分工.md) 明确契约、工作包交接和迁移协调；本次四篇新文档沿用这些组织方法但作为扩展草案，不提升根目录 v1.04 版本。

**隔离决策的量化背景。** [AC-10 修复后分段复测](LiveStream-工程问题与项目讲解.md#ac-10-修复后分段复测) 记载 2026-11-25 同机、双 JVM 的短测：5,000 条连接保持 100 秒，弹幕 P95 1,151 毫秒，CPU 峰值 100%，可用内存最低 927 MiB；混合秒杀期间有 9,373 条打赏事件与 100 条建单事件仍待投递。固定 200 条积压另有 11.187 秒恢复并零对账差异的记录。该证据不能用于给 Agent 框架做性能排名，但支持模型与业务运行池、Agent 查询与交易连接池、异常事件和原消息流隔离，并在 C-AG0/G4 单独评估新增 PostgreSQL 的资源开销。

## 3. ADR-AG-001 · Python 与 Java 的职责边界

| 方案 | 优势 | 对本仓库的代价/风险 | 决策 |
| --- | --- | --- | --- |
| Java 单进程引入 Spring AI 或 LangChain4j | 同语言、同 Maven；可直接调用内部业务接口；Spring AI 官方兼容说明覆盖 Boot 4.1.x 的 2.0.x 系列 [R10]，LangChain4j 提供 Boot 4 starter [R11]。 | 需要防止 LLM 等待、批量查询和故障恢复挤占正在处理交易和长连接的进程；持久多步协作、审批恢复和 Agent 状态需专门设计；现有 POM 无 AI 依赖。 | 暂不选。若明确必须单语言/单部署，可重评，不假定 Java 框架做不到。 |
| 全部迁移交易到 Python 或四 Agent 各自微服务 | AI 服务可单独扩容。 | 重复钱包/订单/库存事务、授权和消息系统；四个独立部署共享数据权限与审批更复杂，与模块化单体原则冲突。 | 排除。 |
| 一个 Python Agent 服务（内部 API、读侧 worker、后置动作执行角色）+ Java 模块化单体 | 独立资源/发布/模型依赖；四个 Agent 共用基础设施；Java 规则和 M4 能力保留。 | 增加内部 API 认证、跨服务任务状态和独立 Agent 数据库运维；需要契约、幂等和中断恢复。 | 采用。 |

Java 负责身份、任务授权、业务查询与指标口径、审批记录、实际业务动作、权威结果；Python 负责自然语言理解、受限工具选择、证据编排、模型、报告和可恢复任务；模型不持有数据库、RabbitMQ 管理凭据或 Java 写凭据。执行角色是同一 Python 代码库独立进程（独立凭据），不算第五个 Agent。

## 4. ADR-AG-002 · 编排框架比较

### 4.1 能力对照

| 候选 | 经官方文档核对的能力 | 本系统的判断与取舍 |
| --- | --- | --- |
| LangGraph（Python） [R01–R04] | Graph 工作流、子图、持久检查点、人工 interrupt/resume，故障恢复可重执行节点。 | 显式状态和条件路由适合诊断 DAG、并行取证及统一审批出口。需独立调度、业务动作幂等、权限和外置监控；学习成本中等。首选。 |
| Microsoft Agent Framework（Python） [R08–R09] | 图工作流、条件边、并发分支/汇聚、checkpoint 和 HITL 请求/响应。 | 最接近的备选，有清晰图边界。持久化后端、版本升级兼容、Python API 与本仓库的集成仍需跑 PoC；不把尚未验证的能力记作不可用。 |
| OpenAI Agents SDK（Python） [R05–R06] | agent-as-tool / handoff、结构化输出、工具人工批准、RunState 序列化暂停与恢复。 | 适合以工具调用/对话为主的 Agent；能够实现审批，但本项目偏显式 DAG、跨域分支与每阶段重启恢复，需要更多应用级编排；不因 Codex 使用 OpenAI 就锁定运行时模型厂商。 |
| CrewAI Flows + Crews（Python） [R07] | 具备有状态 Flow、持久化、异步人工反馈及恢复；可结合专业角色协作。 | 不是只能做自由对话。适合原型与报告，但把跨域流程、检查点和严格固定的审批出口纳入本项目需验证恢复语义及生产级共享持久化。不采用自动角色自治模式。 |
| 轻量自研 Python 编排（枚举状态 + handler + DB 调度） | 无额外编排依赖，可定义确定性流程并复用 MySQL。 | 简单顺序流程成本低；本项目还要编写 fan-out/fan-in、持久检查点、部分分支恢复、人工暂停、版本迁移及诊断工具。若范围缩小到固定只读脚本则更合算。 |
| Spring AI / LangChain4j + Java 自有编排 [R10–R11] | Java 工具调用、结构化交互与模型接入；LangChain4j 有 agent/workflow API。 | 本机依赖原生集成有优势，但仍要验证与统一工作流恢复和审批边界的组合；鉴于交易进程隔离目标，作为约束变更后的备选而非叠加框架。 |

### 4.2 加权决策（项目适配度，非性能测评）

分数 1～5：1 表示基本由项目自建，3 表示可用但补齐成本明显，5 表示已核对有直接匹配机制。权重由本项目审批、恢复以及混合组织的关键性决定。总分为各列“分数 × 权重”之和再除以 5；不代表框架普适质量或生产实测。

| 方案 | 混合/可审图 20% | 持久/故障恢复 25% | 人工中断 20% | 工具与模型适配 15% | 现有工程/运维代价 10% | 测试/演进 10% | 总分 /100 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| LangGraph | 5 | 5 | 5 | 4 | 3 | 4 | **91** |
| Microsoft Agent Framework | 5 | 4 | 5 | 4 | 3 | 3 | 84 |
| OpenAI Agents SDK | 3 | 4 | 4 | 4 | 3 | 4 | 74 |
| CrewAI | 4 | 3 | 4 | 4 | 3 | 3 | 71 |
| 轻量自研 | 4 | 2 | 2 | 4 | 5 | 2 | 60 |
| Java 框架 + 自有编排 | 3 | 2 | 3 | 4 | 4 | 3 | 60 |

### 4.3 使用与不使用

- 采用 `StateGraph` 的显式节点/条件边、独立图与复用子图、线程级 checkpoint、`interrupt`/`Command(resume=...)`。跨域 Orchestrator 是薄图而非额外业务 Agent；简单任务不经过它。跨域子图采用调用级状态及独立证据输入/输出，审批等待只在顶层共用控制节点。
- 框架仅提供运行机制。统一路由、预算、工具能力、审批、任务列表、租约、证据、审计、重试分类和 API 幂等仍需应用层。官方文档说明恢复时中断节点从头执行、外部副作用不在检查点事务内 [R02–R03]，因此不能将写操作放进通用模型工具循环。
- 可用 `langchain-core` 或窄接口封装模型/工具，以 C-AG0 锁定结果为准；不叠加 CrewAI/Agents SDK/额外通用代理框架，不要求 LangSmith 托管或商业平台。模型供应商、费用、数据留境和访问权限另行配置。

## 5. ADR-AG-003 · 持久化选型与新增依赖

| 存储 | 角色与限制 |
| --- | --- |
| 现有 MySQL | 业务表、会话、授权、审批、动作回执、`ops_audit`，新增控制表由 Java/Flyway 管理。禁止 Python 直接连接业务库；Python 与 Java 不共享数据库事务。 |
| 新增 PostgreSQL（推荐） | 用上游 `AsyncPostgresSaver`（`langgraph-checkpoint-postgres`）保存流程检查点；独立 schema 保存 Agent task、inbox、job、证据和运行审计，由 Python 负责迁移。独立账号、内网、备份与保留；多 worker 前必须验证并发、恢复及资源成本。 |
| SQLite（仅开发单进程/合成数据） | 可用上游 saver 快速验证重启与中断；不用于多 worker 或真实业务写动作联调，不作为线上回退手段。 |
| 现有 Redis / RabbitMQ | Redis 仍由 Java 承担缓存/限流等职责；RabbitMQ 是通知传输而非任务/审批真相。两者故障不应导致审批遗失。 |

上游 [checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers) 推荐 SQLite 用于实验/本地，提供 PostgreSQL 生产实现；官方 [集成清单](https://docs.langchain.com/oss/python/integrations/checkpointers/index) 还列出 Redis 等选项，但未列 MySQL。因此不宣称 LangGraph 不支持自定义 MySQL，也不为复用现有 MySQL 立刻自研 saver；现有 Redis 没有经过 Agent 长期持久、隔离与恢复验证。新增 PostgreSQL 是真实部署代价，需 C-AG0 核准。

**依赖建议（未安装）：** Python 3.12、FastAPI、Pydantic、httpx、LangGraph、Postgres saver / psycopg、候选 aio-pika、受限模型适配器、pytest；锁定相互兼容版本与 Python 环境，记录许可证和依赖安全审阅。独立 DB 的加入以 Compose 文件扩展、备份、恢复测试为前提，不改父 POM。仅有一台开发机且暂不允许 PostgreSQL 时，可先开发/PoC SQLite，只读运行；若生产条件强制只能 MySQL，则回到 C-AG0 比较有维护保证的 saver 与自研有限状态机，不能静默以进程内存替代。具体版本、驱动和迁移工具由 PoC 与锁定文件决定。

## 6. ADR-AG-004 / 005 · 行为审批和事件隔离

- 所有 Agent 发起、会改变业务或对外可见状态的动作先登记候选（Agent 控制状态），再由不同于申请人的当前有权 ADMIN 审批。Python 只在 Java 的权威批准有效后让隔离执行角色调用 Java 动作网关。动作网关重验审批及业务状态，在原业务事务内复用受控服务并记录独立回执。未审批不能进入业务服务；也不能以退款申请、重放、运行对账等名称绕过审批。
- 第一阶段只开放一个最小执行动作 `OUTBOX_REPLAY`，事件类型仅 `seckill.entitlement.requested`（前提是既有业务代码基线与集成测试通过）。其余退款、关单、重建库存、运行对账、认领差异、修改活动/账号、重启服务等仅给处理建议或由现有人工运营界面完成；不受 Agent 自动控制。既有 Java 自主定时任务仍按原规则执行，从不由 Agent 代理。
- 现有 `livestream.events` 仅包含五类现有业务事件（并非失败事件流）。Agent 不绑定现有业务 exchange，不消费业务队列/死信、不借业务 Inbox。新增 `livestream.agent.events` 及独立可靠投递记录，把异常摘要、人工任务和审批通知送入 Agent；Java 侧原定时恢复继续工作。双侧入箱/回执幂等保证重新收到消息不会重新批准或执行。RabbitMQ publisher confirm 与消费 ACK 分属不同边界 [R12]。

## 7. 技术验证关口与决策回退

进入实现前验证：① 单 Agent 直路和 Orchestrator 双域汇聚；② PostgreSQL 检查点允许停止进程后恢复同一任务；③ 人工中断、拒绝、晚到/重复决定和版本固定；④ 独立执行角色与 Java 假接口/后续真实动作的授权和幂等；⑤ 消息提交后 ACK 丢失、批准通知丢失与未知执行回执；⑥ 依赖版本、模型结构化输出、隐私/费用、运维资源。成功条件、合格证据及阻断规则见[实施计划 C-AG0](LiveStream-Agent分阶段实施计划.md)。

如果 LangGraph 选定版本/依赖不能通过检查点或中断的关键测试，优先用同一套应用契约对 Microsoft Agent Framework 做同口径 PoC；如果业务最终只有两三个固定顺序只读查询且不要求图恢复，可重评轻量自研。无论替换框架与否，**Java 权威审批、业务不变量和独立事件通道不回退**。

## 8. 外部参考（官方资料，2026-12-01 查阅）

| 编号 | 链接与用途 |
| --- | --- |
| R01 | LangGraph [Workflows and agents](https://docs.langchain.com/oss/python/langgraph/workflows-agents) · [Subgraphs](https://docs.langchain.com/oss/python/langgraph/use-subgraphs) · 检查图模式、子图状态的适用性。 |
| R02 | LangGraph [Interrupts](https://docs.langchain.com/oss/python/langgraph/interrupts) · 检查人工暂停、恢复同一 thread 及节点重执行。 |
| R03 | LangGraph [Fault tolerance](https://docs.langchain.com/oss/python/langgraph/fault-tolerance) · 检查故障重执行和外部副作用边界。 |
| R04 | LangGraph [Checkpointers](https://docs.langchain.com/oss/python/langgraph/checkpointers) · [Checkpointer integrations](https://docs.langchain.com/oss/python/integrations/checkpointers/index) · 核对存储选项与自定义契约。 |
| R05 | OpenAI Agents SDK [Agents](https://openai.github.io/openai-agents-python/agents/) · 多 Agent 两类组织、结构化输出。 |
| R06 | OpenAI Agents SDK [Human-in-the-loop](https://openai.github.io/openai-agents-python/human_in_the_loop/) · [Run state](https://openai.github.io/openai-agents-python/ref/run_state/) · 审批、运行态序列化与恢复。 |
| R07 | CrewAI [Flows](https://docs.crewai.com/en/concepts/flows) · [Human Feedback in Flows](https://docs.crewai.com/en/learn/human-feedback-in-flows) · 有状态编排与异步反馈。 |
| R08 | Microsoft Agent Framework [Workflow concepts](https://learn.microsoft.com/en-us/agent-framework/concepts/workflows/?pivots=programming-language-python) · 图执行模型。 |
| R09 | Microsoft Agent Framework [Checkpoints](https://learn.microsoft.com/en-us/agent-framework/workflows/checkpoints?pivots=programming-language-python) · [HITL](https://learn.microsoft.com/en-us/agent-framework/workflows/human-in-the-loop) · 检查点与外部请求。 |
| R10 | Spring AI [Getting Started](https://docs.spring.io/spring-ai/reference/getting-started.html) · [Tool Calling](https://docs.spring.io/spring-ai/reference/api/tools.html) · Boot 版本说明及工具调用。 |
| R11 | LangChain4j [Spring Boot Integration](https://docs.langchain4j.dev/tutorials/spring-boot-integration/) · [Agents and Agentic AI](https://docs.langchain4j.dev/tutorials/agents/) · Java 集成与 Agent 工作流。 |
| R12 | RabbitMQ [Reliability Guide](https://www.rabbitmq.com/docs/reliability) · [Acknowledgements and Confirms](https://www.rabbitmq.com/docs/confirms) · 至少一次交付与确认边界。 |

以上只支持功能选型；性能、安全性、成本和锁定版本以项目集成测试为准。
