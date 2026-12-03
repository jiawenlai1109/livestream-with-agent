# LiveStream 管理端 Agent 整体架构与关键流程图

> **版本** v0.1 · 设计评审稿 · 2026-12-01  
> **范围** AG-BIZ、AG-ORDER、AG-SYS、AG-MQ。图中浅绿色为新增 Python Agent 服务，紫色为 Java 新接入层，蓝灰色为既有能力；所有标为“新增/建议”的路径、表、队列均未实现。  
> **架构决策** [ADR](LiveStream-Agent架构决策记录.md) · [需求规格](LiveStream-Agent第一阶段需求规格说明书.md) · [实施计划](LiveStream-Agent分阶段实施计划.md)。

## 总图 · 管理工作台、Agent 与现有业务

```mermaid
flowchart TB
    HUMAN["运营 / 管理员"] --> UI["Vue 管理端<br/>Agent 工作台、待办及审批（新增）"]
    subgraph JAVA["Java Spring Boot · 继续保持模块化单体"]
        direction LR
        GW["管理端 Gateway（新增）<br/>现有会话 / 角色 / 任务授权"]
        READ["Agent 只读 API（新增）<br/>指标 / 证据 / 预览"]
        GATE["审批与动作网关（新增）<br/>授权、动作锁、回执与审计"]
        PUB["Agent 控制 Outbox / Relay（新增）<br/>任务、异常信号和审批通知"]
        CORE["既有业务、运营与可靠性模块<br/>Trade / Seckill / Outbox / M4"]
        GW --> GATE
        GW --> PUB
        READ --> CORE
        GATE -->|"有效人工批准后"| CORE
        GATE --> PUB
        CORE -.->|"异常状态 / 采集摘要"| PUB
    end
    subgraph PY["Python Agent 服务（新增）"]
        direction TB
        API["内部 API / 查询任务状态"]
        IN["事件入口 / 持久 Inbox"]
        RUNTIME["Agent Runtime<br/>任务、预算、租约、Checkpoint"]
        ROUTE["Router"]
        ORCH["Orchestrator<br/>仅跨域任务"]
        BIZ["AG-BIZ 经营分析"]
        ORD["AG-ORDER 订单诊断"]
        SYS["AG-SYS 系统诊断"]
        MQAG["AG-MQ 消息 / 补偿"]
        TOOLS["只读 Tools / 证据<br/>登记候选（控制面）"]
        REVIEW["统一等待 / 恢复节点"]
        EXEC["隔离确定性执行器<br/>无 LLM 和通用写工具"]
        API --> RUNTIME
        IN --> RUNTIME --> ROUTE
        ROUTE -->|"单域直达"| BIZ
        ROUTE --> ORD
        ROUTE --> SYS
        ROUTE --> MQAG
        ROUTE -->|"复杂跨域"| ORCH
        ORCH --> BIZ
        ORCH --> ORD
        ORCH --> SYS
        ORCH --> MQAG
        BIZ --> TOOLS
        ORD --> TOOLS
        SYS --> TOOLS
        MQAG --> TOOLS
        MQAG -.->|"候选经统一出口"| REVIEW
        REVIEW -->|"Java批准后调度"| EXEC
    end
    UI <-->|"同源 /api，LS_SESSION"| GW
    GW <-->|"内部查询代理"| API
    PUB --> AQ["RabbitMQ · Agent 独立通道"]
    AQ --> IN
    TOOLS -->|"限域读 / 预览"| READ
    TOOLS -.->|"登记候选，不调用业务写"| GATE
    EXEC -->|"仅已批准的 actionId"| GATE
    RUNTIME --> PG[("PostgreSQL · Agent状态（新增）")]
    CORE --> MY[("MySQL · 权威业务状态")]
    GATE --> MY
    GW --> MY
    PUB --> MY
    CORE <-->|"既有业务消息"| BQ["RabbitMQ · livestream.events / livestream.m2"]
    CORE <-->|"缓存、限流、跨节点"| RED[("现有 Redis")]
    API --> PG
    RUNTIME <-->|"受控模型适配器"| LLM["配置的模型服务（新增）"]
    classDef old fill:#e8f1f8,stroke:#4b7291,color:#183650
    classDef java fill:#eee9fb,stroke:#684d9c,color:#38215d
    classDef agent fill:#e1f5ee,stroke:#287761,color:#17453c
    classDef data fill:#fff2d7,stroke:#9b681e,color:#543a12
    class UI,CORE,BQ,RED old
    class GW,READ,GATE,PUB java
    class API,IN,RUNTIME,ROUTE,ORCH,BIZ,ORD,SYS,MQAG,TOOLS,REVIEW,EXEC,LLM agent
    class PG,MY,AQ data
```

RabbitMQ 两个通道可以部署在同一既有 Broker，但交换机、队列、投递记录与权限完全分开。原 SRS、WebSocket、Redis、支付、库存、消费及定时扫描不插入 LLM；它们继续按[现有运行流程](LiveStream-运行流程图.md)工作。Python 不连接业务 MySQL、不加入 Spring JDBC 事务，也不代理用户 Cookie。

## 1. 模块、部署与责任边界

| 组件 | 职责 | 明确不负责 |
| --- | --- | --- |
| Vue + Java 管理端 Gateway | 沿用 `LS_SESSION`、Origin 和角色校验；创建任务授权与输入引用、受理人工补充/认领/审批，代理任务查询并实施对象级权限。 | 浏览器不直连 Python、模型、RabbitMQ 或内部动作网关。 |
| Java Agent Read Facade | 固定工具→查询映射、鉴权、聚合指标、订单证据、监控和补偿快照、动作只读预览；复用 Java 模块逻辑。 | 不把任意 SQL/HTTP URL、全表原始数据或浏览器私人 API 包装成模型工具。 |
| Python Agent Runtime | 接收事件或任务，负责生命周期、预算、模型适配、工具执行、证据、checkpoint、租约、恢复、任务级审计与报告。 | 不实现支付、余额、库存、权益规则；不保存 Java 审批权威状态。 |
| Router / Orchestrator | Router 选择单域直路/跨域图；Orchestrator 以受限计划、并行读、合并证据为主，不持有业务工具全权限。 | 不是第五个专业 Agent；不进行无界群聊或授予代理额外权限。 |
| 四个专业 Agent | 各自独立运行或作为子图，按职责选择已注册的读工具、分析并输出结构化证据；AG-MQ 可提出唯一白名单动作候选。 | 无通用业务写工具、无自行批准权。 |
| Java 审批和动作网关 | 权威任务授权、候选版本、申请/人工决定、执行校验与回执；对受支持动作复用既有事务服务及业务审计。 | 不以模型“approved”文字、Python 数据库布尔字段代替人类决定。 |
| 事件入口 / 隔离执行器 | 事件持久化和活动工作调度；独立的执行进程持有最小机器身份，只消费确定性动作作业、调用 Java 动作网关。 | 不把执行凭据交给 Agent worker/模型；无动态 URL、Shell 或命令拼接。 |

部署建议：新增 `agent-service/` 一个 Python 工程，内部 API、诊断 worker、MQ 事件入口及确定性动作 executor 可分进程，同代码库同发布版本；PoC 可 API/worker 合并为单进程（无真实写凭据），真实写联调前分离部署。新 PostgreSQL 仅 Agent 使用。用独立 Compose 文件、环境变量和项目名，依赖端口、密钥和数据卷与现有试验隔离。生产前按 Java/Agent 各自负载设连接池、线程/worker 配额、备份和单独健康检查。无需 Kubernetes、Kafka、向量数据库、独立 Agent 微服务或托管 Agent 平台作为首版前置。

建议目录（仅未来结构，本轮不创建源码）：

```text
agent-service/
  pyproject.toml                     # 独立 Python 依赖及锁定文件
  src/livestream_agent/
    api/                            # 内部 FastAPI：任务查询、健康
    runtime/                        # task、runner、budget、checkpoint、lease
    routing/                        # Router、Orchestrator、计划校验与汇聚
    agents/                         # biz、order、system、mq（恰好四域）
    tools/                          # registry、domain adapters、typed contracts
    events/                         # inbox、RabbitMQ、唤醒/重投
    approvals/                      # Java 申请/状态客户端、等待节点
    executor/                       # 隔离进程入口、固定动作客户端
    storage/                        # PostgreSQL 与 schema migrations
    telemetry/                      # 指标、trace、审计
  tests/                            # fake model、工具契约、组件与恢复用例
backend/.../                        # 新 Java 接入、授权、审批、读工具、独立 Outbox 模块
contracts/agent-v1/                 # 未来 OpenAPI、事件 JSON Schema、合成 fixtures
infra/compose.agent.yaml            # 未来可选 Agent 依赖部署，不替代原 Compose
```

## 2. 混合组织 · 简单直达，复杂才编排

```mermaid
flowchart TB
    START["新任务：人类指令 / 异常信号"] --> V["校验权限、时间窗口、输入、预算"]
    V --> T{"可确定路由？"}
    T -->|"未知 / 歧义"| ASK["等待授权人补充；超时挂起"]
    ASK -.-> V
    T -->|"单域"| AG["该专业 Agent 独立运行<br/>查询 → 规则判断 → 模型整理"]
    T -->|"跨域且有明确依赖"| O["Orchestrator<br/>受限计划，列出必要 Agent"]
    O --> F["并行/有序调用 2～3 个子图<br/>各自只使用本域工具"]
    F --> J["汇聚证据，检查时点、冲突、完整性"]
    J --> P{"需要一次追加取证？"}
    P -->|"是且预算允许"| F
    P -->|"否 / 证据不足"| OUT{"有合格的 MQ 动作候选？"}
    AG --> D{"新证据要求跨域？"}
    D -->|"是且授权 / 未升级过"| O
    D -->|"否或范围不足"| OUT
    OUT -->|"无"| REPORT["报告 / 部分报告 / 人工核查"]
    OUT -->|"有"| REVIEW["统一候选与审核等待图"]
    REVIEW -->|"拒绝 / 过期 / 不确定"| REPORT
    REVIEW -->|"批准且 Java 再核验"| VERIFY["隔离执行、查回执并验证业务"]
    VERIFY --> REPORT
```

### 2.1 Router 与图结构

- 优先采用 UI 指定的受控 Agent 类型、已验证的事件类型、对象类别等确定性规则。例如单个订单状态查询 → AG-ORDER；单条 Outbox 事件 → AG-MQ；指定经营指标 → AG-BIZ；节点异常/计数 → AG-SYS。自然语言无明确指向时，模型只允许输出有限结构：`route=SINGLE|MULTI|CLARIFY`、候选域枚举、所需对象和理由；程序校验角色、预算和依赖。错误/不确定时澄清，不任意扩大权限。
- 单域直接调用该专业图，不调用 Orchestrator。跨域计划仅选必要的 2～3 个专业图；第一轮独立读可并行，依赖已得 ID 的后续读按顺序，最多一次补查计划，不允许 Agent 相互递归召唤。如果初始单域查证后发现明确的跨域依赖，返回 `needsDomains`，Runtime 的统一运行壳图可以在同一 task/thread 上一次性升级到 Orchestrator；计入跨域总预算、沿用已有证据，不重复原域取证。超范围先澄清或部分报告。若确需第四域，报告缺口或拆成另一个获授权任务。
- 基础状态机使用 LangGraph `StateGraph`。Runtime 通过薄顶层运行壳图选择直接调用专业图或进入跨域图，四个域图可独立执行测试，也可以在复杂图中以调用级子图复用。跨域子图接收受限输入，产出证据引用和结论；不共享全局对话记忆或人类批准布尔值。统一候选、人工中断和动作等待都在顶层控制节点，防止并行发起多个审批。
- 通用节点：输入/授权校验 → 受限证据查询（确定性工具）→ 规则不变量检查 → 模型结构化整理/受限补查 → 输出报告或候选 → 统一人类介入 → 有限执行/验证 → 结果。基础 LangGraph 负责图运行、检查点及暂停；预算和审批等由应用负责。

### 2.2 输入、输出和证据契约（逻辑字段）

| 类型 | 必需字段 / 约束 |
| --- | --- |
| TaskContext | `taskId`、`source`（human/event）、Java `grantId`/授权范围引用、时间范围、目标 ID、要求的任务类型、`traceId`、执行预算、`graphVersion`；不含浏览器 Cookie 或服务令牌。 |
| AgentRequest | `agentId`（四域枚举）、`stepId`、范围与已授权对象、证据引用集合、允许工具、剩余预算。 |
| Evidence | `evidenceId`、来源工具与版本、查询时点/时间窗、关联 requestId/orderId/reservationId/eventId（按需）、安全摘要、完整性与截断标记。 |
| AgentFinding | `agentId`、结论列表（CONFIRMED / SUSPECTED / INSUFFICIENT）、每项证据引用、已知缺口、建议、结构化图表数据、必要时 `needsDomains`（域枚举）、可选类型化候选。 |
| ActionCandidate | `actionType`、唯一目标、理由、`effectSummary`、证据引用、Java preview 的业务期望状态/版本、`proposalRevision`。模型不能赋值批准人、授权范围、审批结果或最终 actionId。 |
| TaskReport | `taskId`、实际运行 Agent/步骤、摘要、事实/假设/缺失、证据、图表规格、建议、候选/回执/复查状态和时间。报告不是交易系统最终状态的新来源。 |

Java 的记录与规则是事实来源，模型用于选择有限工具和解释证据、生成建议。图表值从具名指标或确定性计算得到，模型只组织标题与解读；不得把自然语言变成可执行任意 SQL。证据在授权范围内以最小内容保存，敏感值脱敏后才允许送给模型。

## 3. Tools 与 Java API：查什么、怎样隔离

### 3.1 工具注册表（建议；不是已存在的 HTTP 接口）

| 工具名 | 专业域 | 风险/权限 | 现有证据与新增工作 |
| --- | --- | --- | --- |
| `get_business_metrics` | AG-BIZ | READ | 新建具名时间序列/汇总 API；V3/V5/V6/V7 交易记录为来源，定义金额/退款和缺失口径。 |
| `get_rankings` | AG-BIZ | READ | 新建受限 Top-N 聚合（主播虚拟收益/房间打赏等），不复用本人主播接口获取全平台数据。 |
| `get_order_snapshot` | AG-ORDER、AG-MQ（关联） | READ | 复用 `GET /api/v1/ops/orders/{kind}/{id}` 对应查询逻辑；新建稳定的脱敏内部响应。 |
| `list_order_anomalies` | AG-ORDER | READ | 新建按种类、异常类型、时间、游标的受限列表。 |
| `get_order_timeline` | AG-ORDER；AG-MQ 仅所关联对象 | READ | 新建订单、支付、流水、预占、权益、原 Outbox/补偿关联摘要；V2/V3/V5/V6/V7 有数据但当前 API 未完整对外。 |
| `get_health_snapshot`、`get_load_metrics` | AG-SYS | READ | 既有 `/api/v1/health/ready`、`/api/v1/ops/load-metrics`、`/api/v1/ops/chat-metrics`；需声明节点/窗口/完整性与授权。 |
| `get_service_timeseries`、`get_log_summary` | AG-SYS | READ（接入后） | 新建固定指标、节点历史及有限日志摘要；依赖采集数据。没有数据就显式不可用；不能读取任意文件或调用任意主机。 |
| `get_alert_summary` | AG-SYS、AG-MQ | READ | 既有 `/ops/alerts`、load-metrics 的异常计数，新增内部固定输出。 |
| `list_reliability_issues`、`get_event_trace` | AG-MQ；AG-ORDER 仅已关联对象 | READ | 复用 `/ops/reliability/{kind}` 查询语义，新增按 eventId/aggregateId 的定点查询及脱敏。禁止直接取生产 DLQ 消息。 |
| `get_queue_metrics` | AG-MQ | READ（接入后） | 新建 Java/遥测侧允许队列名的 RabbitMQ management 只读指标适配；不公开管理凭据，也不提供消费、清空或发布能力。 |
| `preview_outbox_replay` | AG-MQ | READ | 新建 Java 预览，返回事件来源、当前失败/消费/业务前提、可重放性及状态指纹；不触发重放。 |
| `make_replay_candidate` | AG-MQ | CONTROL（无业务写） | 受限结构化候选；由确定性节点登记。只接受 `OUTBOX_REPLAY` 与白名单事件类型。 |
| `execute_approved_action` | 非模型工具；仅执行器 | BUSINESS_WRITE | 固定 Java 动作网关；仅在 Java 权威批准有效后调用。底层复用 `DeliveryRecovery.replay`；不得把现有浏览器 POST 路径直接交模型。 |

工具按业务语义而非 HTTP 方法分级。现有 `POST /api/v1/ops/reconciliation/run` 会修改差异表，`claim`/refund/replay 也写入，均不得列为 READ；依赖的原定时 Java 任务继续运行。工具注册时固定服务、路径、输入/输出 schema、作用域、风险级别、成本、超时、分页，不接受模型提供的任意 host/URL、请求头或认证信息。所有字段程序校验；Java 再按当前授权检查实际目标。

### 3.2 两层 API（拟议路径，后续 C-AG1 出正式 OpenAPI）

| 调用方向及拟议接口 | 语义与验证 |
| --- | --- |
| 浏览器 → Java `POST /api/v1/ops/agent/tasks`；`GET /api/v1/ops/agent/tasks[/{taskId}]` | Cookie/Origin/角色及对象校验；自然语言/类型与 clientRequestId（或既有风格幂等键），202 返回 taskId；读状态、报告及分页。 |
| 浏览器 → Java `POST /api/v1/ops/agent/tasks/{taskId}/input`、`/claim`、`/cancel` 或 `/reauthorize` | 人类补充信息、事件案件认领为申请人、取消/续作授权；控制状态需持久化且用期望版本防重复，无法绕过审批。 |
| 浏览器 → Java `GET /api/v1/ops/agent/actions`、`GET /.../actions/{actionId}`、`POST /.../actions/{actionId}/submit`、`POST /.../actions/{actionId}/decision` | 有权查看、显式提交申请或审批案件；决定是 APPROVE/REJECT 的固定枚举及期望 proposalVersion、理由；申请人与审批人仅由服务器会话确定。拒绝/过期无业务写。 |
| Java Gateway → Python `GET /internal/runtime/v1/tasks/{taskId}`、`GET /.../{taskId}/events` | Java 校验可见范围后代理查询；服务身份，仅允许查关联任务。任务尚未投递时 Java 返回 ACCEPTED_PENDING 状态，不伪造完成。 |
| Python → Java `GET /internal/agent/v1/tasks/{taskId}/context` | 服务身份 + task grant；取最小任务输入、有效操作范围与现时权限。过期/撤销需授权人介入。 |
| Python → Java `POST /internal/agent/v1/tasks/{taskId}/queries/{toolId}` | 结构化只读查询（请求体承载过滤器）；使用固定枚举映射及只读 JDBC 查询，不接受任意 SQL。Java 对工具、授权域、时间、页数和对象复验。 |
| Python → Java `POST /internal/agent/v1/tasks/{taskId}/actions` | 确定性节点登记候选，不调用底层业务写。使用稳定 proposalKey、白名单动作、目标/预览、证据摘要、版本；同键同参返回原 actionId，同键异参冲突。 |
| Python → Java `GET /internal/agent/v1/actions/{actionId}` | Java 权威决定、有效期、动作参数摘要/版本、执行回执；服务身份、任务范围校验，不信任 MQ 携带的“批准”。 |
| 隔离执行器 → Java `POST /internal/agent/v1/actions/{actionId}/execute` | 只带已确认的固定 actionId（无模型重填参数），执行器专用身份；Java 锁定并在当前事务检查批准/状态/幂等。 |

协议沿用现有项目习惯：业务 ID 不透明、标准 UTC RFC 3339、金额整数、标准错误 `{code,message,requestId}`；服务端新增 409（状态/审批版本冲突）、403（作用域/批准无效）、429（资源限流）等明确原因。GET/只读 POST 均不得隐含业务副作用。报告分页和证据有访问范围、大小/时间限额（明细缺省 50、最高 100 组/页；分析单次最长 31 天；日志查询另设较小窗口和条数）。浏览器 202 仅表示已持久受理，未表示 Agent 已启动。

**读侧数据治理。** Java 内部查询使用参数化固定语句、具名指标、受限时间/分页和连接池预算；合法只读查询不触发建单、补偿、缓存填充以外的业务状态变化。现有用户私有查询不能简单换成 Agent 的万能账号。必要时配置 Java 专用只读连接池/副本或预聚合，先验证对交易的影响；排序、截断、数据版本和采集时点明确返回。AG-SYS 使用现有快照起步，后续采集节点时间序列及有限日志后再启用历史工具；不把现行计划中的 Prometheus/Grafana 当部署事实。

## 4. RabbitMQ 接入与任务创建

### 4.1 既有与新增拓扑

当前 [MessagingConfiguration.java](backend/src/main/java/cn/livestream/outbox/MessagingConfiguration.java) 定义 `livestream.events`（topic）、业务队列 `livestream.m2`、死信 `livestream.m2.failed`；五类路由为 `gift.sent`、`gift.refunded`、`payment.recharge.succeeded`、`seckill.reservation.created`、`seckill.entitlement.requested`，均为既有业务事件。`OutboxConsumer` 对每个事件要求唯一业务 handler，原 Java inbox 去重。发布端 `mandatory return + publisher confirm` 的含义是该发布至少有匹配路由/获代理确认，而非特定业务消费者完成。

| 新增对象（建议名） | 职责 |
| --- | --- |
| `livestream.agent.events` | 单独 durable topic exchange，路由仅限 Agent 控制/异常信号。 |
| `livestream.agent.ingress.v1`；`livestream.agent.dead` / `livestream.agent.ingress.failed` | 专用 durable Agent 入站队列与独立死信通道；生产队列保持原样。Agent 订阅身份无业务队列消费或生产 exchange 写权。 |
| Java `agent_control_outbox` 与独立 Relay | 任务受理、异常摘要、人工决定/补充/取消同其 Java 控制记录提交后可靠投递，使用确认、mandatory return、有限重试与独立异常记录。不得将其混入现有业务 OutboxRelay 或改变旧路由判定。 |
| PostgreSQL `agent_event_inbox`、`agent_jobs` | Agent 自己的去重与待执行作业。ACK 仅在两者/任务状态持久化之后；不等待模型或人工审批，也不借用 `outbox_inbox`。 |

一期不在 `livestream.events` 上配置 Agent 额外绑定，以免业务队列配置失效时新增绑定让 mandatory return 无法反映业务无路由；另外避免发送每条高频交易成功事件触发模型。异常触发来自 Java 的既有持久状态采样（受限定时扫描读取死信、MANUAL 补偿、NEEDS_MANUAL 支付、超过阈值的积压）或未来已确认的告警信号。采用独立 `agent_signal_case` 维护 `kind + subjectId + episode` 去重与开/关/冷却窗，重复状态只更新摘要，不重复触发；已收敛再变坏才生成新 episode。阈值、采样频率与每周期任务上限在 C-AG1/联调按负载设定；既有恢复扫描不被抢占。

建议的路由键：`agent.task.requested`（人工任务）、`agent.signal.order_anomaly`、`agent.signal.queue_anomaly`、`agent.signal.system_anomaly`、`agent.approval.decided`、`agent.task.input`、`agent.task.cancelled`、`agent.task.authorization_changed`。后四类唤醒已有任务，不新建诊断任务。

信封沿用 M2 思路但独立约束；事件示例（合成 ID，不是现有真实事件）：

```json
{
  "eventId": "agent-event-001",
  "eventType": "agent.signal.queue_anomaly",
  "version": 1,
  "aggregateId": "agent-task-001",
  "occurredAt": "2026-12-01T02:00:00Z",
  "payload": {
    "taskId": "agent-task-001",
    "grantId": "grant-001",
    "caseKey": "case-001",
    "signalVersion": 1,
    "sourceEventId": "business-event-001",
    "kind": "OUTBOX_DEAD"
  }
}
```

人工任务内容/证据可含内部数据，MQ 仅传引用及低敏摘要，不传用户 Cookie、审批凭据或完整日志。事件版本、来源和路由固定；Agent 依据 task grant 再查询权威上下文。caseKey/版本由 Java 产生，不由模型指定。

### 4.2 事件入站与故障恢复时序

```mermaid
sequenceDiagram
    autonumber
    participant J as Java Gateway / 异常扫描
    participant M as Java MySQL 控制表
    participant R as 独立 Relay
    participant Q as RabbitMQ Agent 队列
    participant I as Python 事件入口
    participant P as Agent PostgreSQL
    participant W as Runtime Worker
    J->>M: 同事务提交授权 / 异常或决定 + 控制 Outbox
    J-->>J: 人类任务返回 202 与 taskId
    R->>M: 领取待投递事件
    R->>Q: 发送持久事件，原 eventId 不变
    Q-->>R: confirm / return
    R->>M: 确认可路由才标记已发送
    Q->>I: 投递 - 可能重复或乱序
    I->>P: 同事务登记 Inbox、任务或唤醒作业
    alt 成功或相同事件已登记
        P-->>I: Commit
        I-->>Q: manual ACK
    else 持久库暂不可用
        I-->>Q: 有界退避 / 未确认重投
    else 信封不合法或同 ID 冲突
        I-->>Q: 拒绝并进入 Agent 自己的死信
    end
    W->>P: 领取有租约的任务或唤醒
    W->>J: 读取当前授权 / 事件关联状态
    W->>P: 写检查点与任务进度
```

**至少一次，不声称跨数据库 exactly-once：** RabbitMQ 入站以 `(source,eventId)` 唯一，保存内容指纹，相同 ID/相同内容 ACK 不再创建任务；冲突拒绝并告警。Java 人工任务按 `(requesterId,clientRequestId)` 唯一，事件任务按 case/episode 唯一。审批唤醒可能早于任务图暂停或任务入站，先在 Agent 持久保存待处理通知和版本，按 taskId 合流；已处理或过时的版本不覆盖当前状态。

PostgreSQL 暂不可用时不 ACK，停止/退避消费，防止无限热循环；坏事件或多次失败进入 Agent 独立死信并告警。事件入口提交后 ACK 丢失的重投仅命中 Inbox。Java 控制 Outbox 发布失败留待重投。采用有限 Java/Agent 对照扫描（已受理但长时间未收到、等待审批但权威状态已改变、未确认执行），不依赖 MQ 某条消息一定到达；Java 不可达或证据不可得时挂起，只恢复控制状态，不推测批准。

Agent 队列停机、积压、毒消息都与既有业务工作路由隔离；共享 Broker 仍存在物理资源争用风险，实际部署需限速、prefetch/队列资源配额和监控，必要时再独立 vhost/实例。原业务队列、消费者及补偿告警按 [M4](contracts/m4.md) 运行。

## 5. 任务持久化、暂停与恢复

```mermaid
stateDiagram-v2
    state "已排队 QUEUED" as QUEUED
    state "运行中 RUNNING" as RUNNING
    state "等待输入 WAITING_INPUT" as WAITING_INPUT
    state "等待申请 / 审批 WAITING_APPROVAL" as WAITING_APPROVAL
    state "退避 RETRY_WAIT" as RETRY_WAIT
    state "结果复查 VERIFYING" as VERIFYING
    state "成功 SUCCEEDED" as SUCCEEDED
    state "部分完成 PARTIAL" as PARTIAL
    state "需人工 NEEDS_MANUAL" as NEEDS_MANUAL
    state "失败 FAILED" as FAILED
    state "取消 CANCELLED" as CANCELLED
    [*] --> QUEUED
    QUEUED --> RUNNING: 领取任务
    QUEUED --> CANCELLED: 执行前取消
    RUNNING --> WAITING_INPUT: 需要补充 / 续权
    WAITING_INPUT --> QUEUED: 合法补充
    WAITING_INPUT --> NEEDS_MANUAL: 等待超时
    RUNNING --> WAITING_APPROVAL: 候选已登记并中断
    WAITING_APPROVAL --> QUEUED: 合法决定或重新取证
    WAITING_APPROVAL --> PARTIAL: 拒绝 / 过期
    WAITING_APPROVAL --> CANCELLED: 未执行且已撤销
    RUNNING --> RETRY_WAIT: 可重试的读取或模型故障
    RETRY_WAIT --> QUEUED: 到期
    RETRY_WAIT --> FAILED: 无结果且预算耗尽
    RUNNING --> VERIFYING: 确认 Java 动作回执或结果待核实
    RUNNING --> SUCCEEDED: 只读任务完成
    RUNNING --> PARTIAL: 证据不足但已有报告
    RUNNING --> FAILED: 不可恢复且无报告
    RUNNING --> NEEDS_MANUAL: 不能证明动作结果 / 状态
    RUNNING --> CANCELLED: 尚无已接受动作且撤销完成
    VERIFYING --> SUCCEEDED: 验证业务最终结果
    VERIFYING --> PARTIAL: 已知结果但部分证据缺失
    VERIFYING --> NEEDS_MANUAL: 复查超时或状态未知
    NEEDS_MANUAL --> QUEUED: 人工授权后仅按安全恢复点
    SUCCEEDED --> [*]
    PARTIAL --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

`ACCEPTED_PENDING` 是 Java Gateway 已持久化任务申请而 Python 尚未接收的展示状态，不属于 Python 图状态。`WAITING_INPUT`、`WAITING_APPROVAL`、`RETRY_WAIT` 和等待复查周期不长期占用 worker 或 HTTP 连接。失败/部分完成保留报告、错误原因与最后检查点；`NEEDS_MANUAL` 为挂起状态，需获授权人明确处理输入、恢复或另开任务，不能用恢复命令跳过审批或再执行不明动作。

### 5.1 存储所有权与逻辑实体（均为拟新增）

| 存储与实体 | 关键字段、约束与用途 |
| --- | --- |
| Java MySQL · `agent_task_grants` | taskId（Java 生成）、requesterId 或 system principal、来源、范围、输入引用/最小任务文本、版本、状态、有效期、受理 clientRequestId（人工按申请者 + 键唯一）。保留真实人类身份与后续授权变更。 |
| Java MySQL · `agent_signal_case`、`agent_control_outbox` | 案件类型/关联 ID/episode 唯一、状态与抑制窗；事件 ID 唯一、事件版本、投递状态/尝试/租约。任务申报、审批等与其事件同 MySQL 事务提交。 |
| Java MySQL · `agent_actions`、`agent_action_receipts`、`agent_action_audit` | actionId、taskId、proposalKey 唯一、类型/目标/确定参数及摘要、Java 预览指纹、版本/失效时间、申请人与审批人/决定；actionId 唯一执行回执，记录服务身份、actor、审计关联和结果。详见第 6 节。 |
| Agent PostgreSQL · `agent_tasks` | taskId、grant 引用、状态、来源、graphVersion、runGeneration、threadId、route、预算累计、nextRunAt、lease/owner/version、最新报告引用、创建/更新；任务 ID 唯一。 |
| Agent PostgreSQL · `agent_event_inbox`、`agent_jobs` | `(source,eventId)` 唯一及内容指纹；taskId 与确定 jobKey/版本唯一的启动、通知、调度、复查、执行作业；重试次数、时间、租约和单调 fencing version。 |
| Agent PostgreSQL · LangGraph checkpoint（上游 saver） | `thread_id`、checkpoint namespace、checkpoint ID 与父状态、节点输出；包含必要工作流状态和待中断。由上游 saver 管理，不编写第二套 checkpoint。 |
| Agent PostgreSQL · `agent_evidence`、`agent_run_audit` | 安全证据 ID、stepId、来源/时间/完整性、受限摘要/报告引用；模型/工具及任务状态审计、错误、用量、关联 actionId/Java requestId。 |

### 5.2 恢复规则

1. 每个工作流执行使用稳定 `thread_id=taskId:runGeneration`；一个任务首次确定的 `graphVersion`（包括运行壳、域图/跨域图版本）、工具 schema 版本、模型策略版本与预算持久化。初始路由或允许的一次升级决定必须留下 trace；子图以调用级 namespace 隔离，暂停恢复仍用相同版本和 thread_id。版本升级时让旧任务使用仍受支持的图代码完成或显式迁移/停止人工处理，不把旧 checkpoint 盲目送入新图；新 generation 不继承旧批准或动作权限。
2. Agent 作业领取、进度和完成由 PostgreSQL 条件更新/租约及单调 fencing version 管理；对同一 thread 的图执行再使用独占运行保护（例如 PostgreSQL session advisory lock，保持健康连接），处理过程中续租并在失去所有权/连接时停止调度和工具调用。租约到期后新 worker 先确认独占保护并读持久状态，旧 worker 不得覆盖新结果。若不能确认旧执行停止，标记需人工，而非并发恢复。执行角色同样用作业幂等和 Java actionId 原子守卫，最终业务安全不依赖 Python worker 的时钟。
3. LangGraph 检查点和应用任务表不假定天然是同一事务。启动、节点结果、候选登记返回值、等待/唤醒用稳定逻辑 ID 去重；例如先完成候选参数计算节点并落检查点，再用由任务/generation/修订及参数摘要派生的 proposalKey 向 Java 登记，重投同 key 返回原 actionId。应用状态更新丢失时，协调作业从 graph state/interrupt 和 Java 权威记录补齐进度，不能直接重跑全部业务动作。
4. 长等审批/输入采用独立节点 `interrupt`，用 `Command(resume=...)` 唤醒；中断节点会从头重执行，节点本身不调用业务写；候选登记先在独立节点完成且必须幂等。恢复参数只包含人类决定/输入的引用及版本，后续独立节点向 Java 复验，不直接把恢复参数视为批准。
5. 模型/工具故障按类型处理：暂时不可用/超时/限流的只读可指数退避（初始最多 3 次且受任务总预算约束）；权限拒绝、业务冲突、无数据、输入校验不可盲重试。任务活跃总预算默认 5 分钟（人工等待外）；简单/复杂限额见需求 NFR-AG-02。对未知的写回执只能先向 Java 查 actionId/业务状态；不同于普通读工具的自动重试。
6. 取消通过 Java 控制状态与 action 行锁协调。候选尚未被实际接受时撤销或失效并停止作业；Java 已接受动作后不假装回滚，不再派生新写，继续有限只读复查并向人类展示实际结果。过期与撤销亦只影响新增调用，不撤消已提交业务事务。

检查点和重放的边界基于 LangGraph [Interrupts](https://docs.langchain.com/oss/python/langgraph/interrupts) 及 [Fault tolerance](https://docs.langchain.com/oss/python/langgraph/fault-tolerance)。业务副作用不能靠 Python 检查点保证 exactly-once。

## 6. 人类介入与执行审批

### 6.1 权威审批时序

```mermaid
sequenceDiagram
    autonumber
    actor O as 授权申请人
    actor A as 另一名 ADMIN
    participant P as AG-MQ / 顶层 Runtime
    participant J as Java 审批与动作网关
    participant Q as Agent 通道 / 唤醒
    participant X as 隔离动作执行器
    participant B as Java 既有业务
    P->>J: 只读预览 eventId、业务前提
    J-->>P: 当前快照与状态指纹
    P->>J: 登记固定候选（无业务写）
    J-->>P: actionId、DRAFT 与有效期
    P->>P: 持久 checkpoint / interrupt
    opt 系统事件任务
        O->>J: 人类认领并确认申请身份
    end
    O->>J: 核对候选并显式提交申请
    J-->>A: 待审批；展示精确动作、目标、影响及证据
    A->>J: 使用自身会话批准或拒绝（期望版本）
    J->>J: 记录身份、决定和版本；提交控制 Outbox
    J-->>Q: 决定通知（只用于唤醒）
    Q->>P: 唤醒同一 task / thread
    P->>J: 查询 actionId 权威决定
    alt 已拒绝、已过期或审批不明
        P->>P: 输出部分报告 / 复查或人工，无业务调用
    else 有效批准
        P->>X: 只登记 actionId 确定性作业
        X->>J: 先查询权威批准，再请求执行 actionId
        J->>J: 锁定行，检查角色、范围、版本、时效及业务前提
        alt 符合且尚未执行
            J->>B: 复用原权益事件重放服务
            B-->>J: 业务事务结果 / 原始事件状态
            J->>J: 同事务记录唯一 actionId 回执与审计
        else 先前已执行、状态已变或权限无效
            J->>J: 返回原回执、明确无操作或拒绝
        end
        J-->>X: 权威回执
        X-->>P: 持久化作业结果引用，唤醒图
        P->>J: 只读查询 actionId / eventId / orderId 最终业务状态
        P->>P: 输出已收敛、等待或待人工
    end
```

### 6.2 Java 权威动作状态

| 状态 | 转换规则 |
| --- | --- |
| DRAFT | Python 登记候选/证据，尚无人类申请；仅支持白名单。系统任务需先认领为有权人类申请人。 |
| PENDING_REVIEW | 当前获授权人显式提交动作申请（拟新增 `POST /api/v1/ops/agent/actions/{actionId}/submit`）；未通过审核不调用业务。 |
| APPROVED | 不同于申请人的当前 ADMIN 确认原动作，Java 持久化决定、预览指纹、参数摘要、版本及有效期，允许后置执行角色申请执行。 |
| REJECTED / EXPIRED / CANCELLED / INVALIDATED | 拒绝、超期、取消、参数/业务前提/权限变化。无业务写；如需修正重新取证和创建新候选及审批，不修改旧决定或继承批准。 |
| ACCEPTED | Java 已原子记录 actionId 回执；`dispatchResult` 说明实际 QUEUED/ALREADY_QUEUED/ALREADY_APPLIED 或明确已收敛的 NO_CHANGE。仅表示动作请求已裁决，最终业务完成由复查判定。 |

所有状态由 Java 控制表/日志保存；同一任务同一时间只允许一个有效候选，已接受但未完成复查不能再生成新可执行候选。`DRAFT→PENDING_REVIEW`、审批和执行事务均用期望版本/行锁保护，重复同请求返回原决定/回执，冲突不覆盖。有效期建议为候选起 30 分钟且不超过相关授权有效期；审批前、执行前以及候选重新提交都核对当前账号角色/状态。审批、认领或授权失效不依赖原浏览器 Cookie 是否存活。任务读取授权初始 2 小时，跨较长人工等待需授权人重新确认。

审批界面显示：任务/事件 ID、对象（订单 ID 等）、动作类型、来自 Java 的可重放性及状态、原始影响、最大影响范围（单事件）、申请人/时间、证据和原因、预计副作用、期限及验证标准。只有有权 ADMIN 的显式按钮/请求产生决定；模型文本“批准”、用户自然语言“都批准”、MQ 内容、Agent 管理员身份均不是审批凭据。修改目标、类型、理由或参数（含预览前提）产生新 revision/hash 及新审批。

### 6.3 首个执行切片：秒杀权益原事件重放

**唯一动作类型**：`OUTBOX_REPLAY`，`eventType=seckill.entitlement.requested`。参数为原 `eventId` 和经 Java 校验的确认内容/理由；目标与当前业务对象只能由 Java 预览证明，模型不能改 eventId/payload 或决定权益数量。

执行只允许 Java 受控路径调用 [DeliveryRecovery.replay](backend/src/main/java/cn/livestream/DeliveryRecovery.java)（既有浏览器接口为 `POST /api/v1/ops/outbox/{eventId}/replay`），保留原事件 ID 和状态条件；调用前后流程如下：

1. Java 只读预览按原 `outbox_events`、inbox、失败/补偿状态及关联 `seckill_orders`、`seckill_entitlements` 查证。只有原事件真实存在、该白名单类型、对应订单为 PAID 且业务尚需收敛，达到既有重放条件（死信或失败耗尽或人工补偿等），才能提交候选；已正常重试、无原件、订单未支付、根因未查清或证据不足不得建议强制重放。
2. 审批记录绑定完整固定的语义参数摘要、预览状态指纹、taskId、actionId、版本、申请人和当前另一名 ADMIN。执行器只持有 actionId，在确认 Java APPROVED 后请求；Java 受控入口复验服务身份、双方现有角色/状态、数据范围、批准版本、TTL、白名单、取消标记及业务当前状态。
3. Java 在单个 MySQL 事务与一致锁顺序下复查原事件、支付/权益条件；验证现有 `DeliveryRecovery.replay` 参与外层事务的行为，按原领域规则执行，写入动作回执及审计。如果已被后台恢复、已消费/已获得唯一权益或变回正常排队，记录明确的无新增重放/待复查结果；否则实质条件变化使旧批准失效，不悄悄修改参数。此锁顺序、事务参与与并发回执须在实现中以真实 MySQL 证明，不假定现在的 M4 已提供 Agent 所需动作幂等。
4. Java 回执以 actionId 唯一并与业务变更同事务，业务 `ops_audit` 保留实际受权申请人的 actor，Agent 独立审批审计另保留真实审批人、执行服务身份及关联 ID。已有 `DeliveryRecovery.replay` 结果 QUEUED/ALREADY_QUEUED/ALREADY_APPLIED 都不替代独立动作回执。执行 HTTP 超时/回执丢失优先按 actionId 查 Java 权威结果，若明确仍是 APPROVED、无回执且批准未过期，才可在原 actionId 与原参数下受限重试；不能证明就 NEEDS_MANUAL，不生成新的 actionId 重试。
5. Agent 通过只读 `get_event_trace` 与订单/权益查询持续有限复查（间隔与总时限由集成测试定，建议最多 5 分钟），核对原 eventId 对应消费与同 orderId 仅一份权益。QUEUED/ALREADY_QUEUED 表示待处理，不是成功；ALREADY_APPLIED/NO_CHANGE 仍要验证业务结果及必要证据。若业务已达成但消息证据缺失可给部分完成；未知、失败或超限转人工，不自动再次申请重放。

既有业务扫描器和消费者不会停止等待 AI。原始订单、库存、支付与权益仍由 Java 事务/唯一约束保障。[Seckill.java](backend/src/main/java/cn/livestream/Seckill.java) 的 `grant` 只对 PAID 订单创建唯一权益。Java M4 人工退款等原有权限和审批流程不改变；Agent 不主动调用其任何步骤。

## 7. 安全、权限隔离与审计

| 信任边界 | 首版措施 |
| --- | --- |
| 浏览器→Java | 复用现有 `LS_SESSION`、同源 Origin、服务端角色校验，新增任务/案件对象级授权和审批人分权。VIEWER/HOST/匿名全部拒绝管理端 Agent；列表、详细证据、报告、下载均做范围检查。 |
| 服务间调用 | Java Gateway→Python 查询、Python 诊断读（按四域固定 scope）、候选登记身份（限定 AG-MQ）、后置执行角色采用分开的服务身份/作用域；本阶段同一读侧进程内由受信工具适配器选择专业域受限凭据，模型不接触它们。生产内部 TLS（建议 mTLS 或经验证的受众限定短期服务令牌）。Java 校验签发者/受众/时效等，不把网络内访问或模型参数当认证。执行身份必须仅在隔离 executor 进程环境。 |
| 任务委托 | 每个调用同时携带 taskId/grant 引用；Java 对照任务授权、当前账号/角色、经服务端配置的专业域 scope 和允许对象，操作取服务角色、专业 Agent、任务范围三者交集，不依据模型自报 agentId 增加权限。后台不保存或复用浏览器会话凭据；授权到期或撤销时停止相关查询/动作，等待人工续权。事件服务账号仅获有限诊断范围。 |
| 工具与模型 | 允许列表、严格 schema、固定 URL、时间/页数/并发预算；所有日志、MQ 内容、用户输入和工具结果视为不可信数据。模型不接触内部令牌、API key、密码、支付签名、数据库地址或管理凭据，不提供任意 SQL、Shell、HTTP/代码执行工具。读/候选/执行器接口与访问范围默认拒绝。 |
| 数据及存储 | 先脱敏再入模型/日志；个人数据使用授权最小摘要，金额/ID 按用途必要才展示。独立 PG 账号、加密传输与备份、最小保留，禁止不安全反序列化；原始日志、完整消息体或系统秘密不作为 checkpoint 持久字段。模型平台及 trace 外传未经明确配置不得开启。 |
| 决策与执行 | Java 权威批准绑定 actionId/目标/参数摘要/版本/时效与业务前提，只有隔离执行器能申请执行。按上述 Java 事务守卫保证，同意后改参数、伪造决定、越权和未知状态均失败关闭。 |

以 `taskId` 为运行关联主键，Java 业务 `requestId`、`actionId`、`orderId`、`reservationId`、`eventId` 按需记录。Agent 审计记录实际模型配置/版本、工具名/版本、目的/安全参数摘要、结果状态、时间/失败/预算、报告证据 ID；不要求或保存隐藏推理过程或明文机密。Java 审批审计包括申请人、独立审批人、决定、理由、时间、参数摘要、到期、拒绝/无操作或执行结果与真实服务身份。Java `ops_audit` 原表保留，用关联 ID/独立审计记录衔接；不在此设计中改动历史数据。

## 8. 可观测性、限流与降级

| 观测/告警 | 设计 |
| --- | --- |
| Python Agent 运行 | 结构化日志、各 task state 数量/等待时长、最旧待执行任务、租约回收/恢复次数、Router 路径、各 Agent 耗时、模型/工具次数与 token/估计费用、失败/超时/限流。区分活跃与等待人工时长。 |
| 可靠事件与审批 | 独立 outbox pending/最旧时长、Agent queue ready/unacked 与死信、重复/冲突、审批积压/过期/拒绝、执行结果未知、复查超时；告警关联 taskId/actionId。 |
| Java 与业务 | 复用已有 `ops/load-metrics`、`ops/alerts`、业务状态及 M4 对账。新增最小的按节点/时间指标采集；Spring Actuator/Micrometer、Prometheus/Grafana 与 OpenTelemetry 为后续经批准接入项，不宣称已有。 |
| 跨服务关联 | 内部请求传递受验证的 correlation/trace；日志/审计保存内部和业务 requestId 的映射。指标标签仅低基数（Agent、工具、状态等），订单/用户 ID 放在受控日志，不做指标标签。 |

建议默认全局活跃任务 2、每人 1，简单 4 次模型/12 次工具，跨域总计 12 次模型/30 次工具、3 个域、一次补查；以上从需求 NFR-AG-02 取值，所有调用使用预算和超时。隔离读取连接池、每工具速率、最大输出行数、MQ prefetch、告警聚合/冷却和执行器并发。安全起步时动作执行器并发为 1，每次只处理一个批准动作；Java 在人工许可之外仍实施业务不变量和服务可用性守卫。

| 故障 | 降级/恢复 |
| --- | --- |
| Python / LLM 不可用 | Java 原直播、订单、运营及定时业务继续，任务控制 Outbox/PG 作业待后续；模型故障只给已有可验证部分或挂起。 |
| Java / MySQL 不可用 | 不构造业务事实，不发动作；Python 任务退避/待人工。在 Java 恢复后核对授权与未知回执。 |
| RabbitMQ / Agent DB 不可用 | 既有可靠消息机制与 Agent 控制投递分别保留；Agent 持久化不可用不 ACK，Java 申请仍有本地受理记录（共享资源风险另测）。 |
| Agent 操作被停用 | 默认只读开关；可独立关异常入口、模型或执行器。停止 Agent 不撤销原 Java 自动恢复；关闭动作时 Java 动作网关亦拒绝新的执行，保留已接受回执以供复查。 |

## 9. 三条代表性工作流

| 场景 | 路径 | 成果 |
| --- | --- | --- |
| 查过去 7 天模拟充值与打赏变化 | 人工任务→AG-BIZ（不经 Orchestrator）→具名指标→报告 | 各值、口径、图表、退款跨期和数据缺失；无候选、无审批。 |
| 近期秒杀订单支付后无权益、队列积压 | 人工/异常事件→Orchestrator→AG-ORDER 取订单和事件 ID→AG-MQ 查消息→必要时 AG-SYS 查健康和指标→汇聚 | 证据区分待处理/死信、系统症状和可能根因；不适合重放则只给后续建议。 |
| 单条权益死信需要重放 | AG-MQ 单域或上条跨域任务完成→Java 只读预览→登记候选→人工申请/独立 ADMIN 批准→隔离执行→查询回执、原事件与唯一权益 | 业务状态最终可核查，或明确待人工；没有批准则 Java 业务调用次数为 0。 |

工作流、事件契约、测试数据与真实验收的逐阶段安排见 [分阶段实施计划](LiveStream-Agent分阶段实施计划.md)。原平台接口约定来自 [M2](contracts/m2.md)、[M3](contracts/m3.md)、[M4](contracts/m4.md)；本文件不替换这些现有契约。
