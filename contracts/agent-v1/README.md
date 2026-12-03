# Agent v1 契约交接

状态：C-AG1 v1.3.0 开发契约，2026-12-02。用户明确确认原方案 LangGraph + 独立 PostgreSQL，Java REST 为业务边界。C-AG0 的自研建议保留为历史结论，不是最终选型。P10/P11/P20/P21/P22/P23/P30 的只读能力依本目录开发；P40 的固定事件动作入口已实现并默认关闭；关闭时返回 404。

一期仅四个专业 Agent：BIZ、ORDER、SYS、MQ；单域直达，跨域由 Orchestrator 协调。Python 连接独立 PostgreSQL；业务查询、授权、审批及动作权威均属于 Java，不直连业务表。所有业务影响动作需独立人类审批，执行入口默认关闭，唯一拟支持 OUTBOX_REPLAY，事件类型限定 seckill.entitlement.requested。

## 公共约定

不透明字符串 ID；UTC RFC3339 时间；区间左闭右开；金额使用整数最小货币单位，虚拟币单独标识；分页默认 50、最大 100；分析窗口最长 31 天。错误 `{code,message,requestId}`，无数据返回空数组及完整性信息而非捏造零值；401 身份无效，403 无权或授权失效，404 资源不可见，409 状态/版本/幂等冲突，429 限流，503 暂不可用。仅可重试的错误按有界退避重试。

管理端沿用服务端会话及 Origin 检查；任务参与者和作用域必须由 Java 按当前权限确认。服务间凭据分离：Runtime → Java 与 Java → Runtime 使用两个独立 Bearer 凭据，均不传浏览器 Cookie；runtime 可执行固定只读查询并经确定性后处理登记单事件草稿，不向模型暴露写工具；独立 executor 只可执行已批准 actionId。审批人由 Java 会话确定，必须 ADMIN 且与申请人不同。现有 Java 运营角色是平台级权限，P11 再限定当前任务所有者、授权域、当前角色及 grant 有效期，不能虚构已有租户或对象授权模型。

任务状态：QUEUED、RUNNING、WAITING_INPUT、WAITING_APPROVAL、RETRY_WAIT、VERIFYING、SUCCEEDED、PARTIAL、NEEDS_MANUAL、FAILED、CANCELLED。提交 202 只表示持久受理；外部 GET 有 Java 控制状态及 `runtime.available`、`runtime.task`，后一项为 Python 执行状态和结果的来源。`GET /api/v1/ops/agent/tasks/{taskId}/events?after=0&limit=50` 经 Java 所有者鉴权返回 `{available,items}`，不暴露内部凭据。Java CANCELLED 优先于陈旧运行报告。P11 的认领返回 `CLAIM_UNAVAILABLE`，后续系统案件所有权转移待实现。

动作状态：DRAFT → PENDING_REVIEW → APPROVED → ACCEPTED；审批可 REJECTED、EXPIRED、CANCELLED 或 INVALIDATED。申请、决定与执行均带版本或稳定标识；参数变化使批准失效。Java 执行时再次校验审批、目标、当前业务前提和幂等；ACCEPTED 表示已受理，不表示权益已到账，须独立复查。

同一所有者 clientRequestId / proposalKey 同参数返回原结果，异参数 409。所有工具参数由服务端校验，禁止任意 URL、SQL、凭据及模型直接调用业务写。结构化 `filters` 可随创建提交，四域的规则见 metrics.md。`AUTO` 的跨域计划仅接受 `{domains:[{domain,filters}, ...]}`（2–3 个不同专业域），Java 只授予显式计划中的工具；Runtime 校验每个分支自己的工具白名单。AUTO 无明确单域/计划时，不授权任何工具，返回等待补充。`POST /tasks/{taskId}/input` 使用 `{expectedVersion,content?,domain?,filters?}`；授权人可替换结构化过滤条件，AUTO 可缩小到专业域，已明确专业域不能改成其他域。V13 将有效输入独立于原始创建参数保存，输入轮换 grant、更新时间与版本；原 clientRequestId 按原创建参数保持幂等。OpenAPI 和事件 v1 不覆盖旧业务协议。

## 订单诊断会话

`POST /api/v1/ops/agent/conversations` 接收 `{taskId}`，从本人有效范围明确到单笔订单的任务开启会话。显式跨域任务中的单笔订单也可作为起点。重复开启或从任一已关联任务进入时返回原会话。`GET /api/v1/ops/agent/conversations?taskId=…` 返回 `{conversation}`，未关联时该值为 `null`。范围无效返回 400，其他人的任务和会话返回 404。

`GET /api/v1/ops/agent/conversations/{conversationId}` 返回最新 20 条以内的历史，页内按轮次升序排列。更早一页将响应中的 `olderBefore` 作为 `before` 参数，游标轮次本身排除在结果之外。

`POST /api/v1/ops/agent/conversations/{conversationId}/turns` 接收 `{clientRequestId,prompt}` 并返回既有 `TaskView`。202 表示新的一轮订单诊断已受理。每轮沿用会话绑定的订单并获得独立授权，重复提交同一标识及问题会返回原任务。问题变化返回 409。关联任务通过 `/input` 修改领域或过滤条件也会返回 `409 CONVERSATION_SCOPE_LOCKED`。历史轮次仍可通过各自的任务 ID 查看报告。 [工作台用法](../../agent-service/docs/order-conversations.md)

## 消息与恢复

新增独立 durable topic `livestream.agent.events`、队列 `livestream.agent.ingress.v1`，direct DLX `livestream.agent.dead`、routing key `failed` 及队列 `livestream.agent.ingress.v1.failed`；不绑定旧业务 exchange。Java 控制记录与控制 outbox 同事务；Agent 消费后将 inbox 与 job 在独立 PG 中同事务提交再 ACK。eventId 同内容重投去重，异内容冲突隔离；未知版本隔离，乱序通知只触发权威状态回查。`aggregateId == payload.taskId` 是运行时交叉字段约束（JSON Schema 另校验数据形状）。消息不携带秘密、完整证据或批准凭据。LangGraph 使用持久 checkpointer；恢复与图版本不兼容时转人工，不可继承或伪造审批。P11 默认关闭的采样器只对预配置有效 MQ 任务采样近 7 日已 DEAD 原事件，不会实际创建新系统任务。

## 评审和后续门槛

`python contracts/agent-v1/validate.py` 使用 jsonschema 与 openapi-spec-validator；项目已有 `.local/contract-review` 可作为 PYTHONPATH。v1.3 校验包含订单会话开启、追问、重复提交、历史分页以及审批的合成 HTTP 示例、8 类合法事件、5 类非法事件、11 种工具/跨域 filter 和 2 个报告示例。`Report.suggestions` 最多一个诊断草稿，唯一类型 `OUTBOX_REPLAY`，事件白名单 `seckill.entitlement.requested`，包括原事件 ID 与诊断时指纹；不是已登记的 Action、批准或执行授权。G3 在隔离合成环境覆盖拒绝、同人审批、状态变化、到期、授权轮换、重复回执和实际权益消费；生产环境仍保持默认关闭。
