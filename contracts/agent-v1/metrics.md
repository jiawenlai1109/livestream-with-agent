# 具名工具与指标口径

以下为接口设计，非现有能力声明。工具只接受结构化参数、scope、时间窗口与分页；Java 复验对象范围。每次结果包含采集时间、来源、单位、完整性与截断信息。

| 工具 | Agent | 用途与能力状态 |
| --- | --- | --- |
| get_business_metrics | BIZ | 经营统计；现有聚合能力不足的指标须新增具名只读查询，未经确认不输出计算结论 |
| get_order_diagnostics | ORDER | 受权订单及支付、权益关联状态；适配现有订单查询语义 |
| get_system_snapshot | SYS | 使用现有健康与负载快照；历史时序、P95、节点覆盖率未证实，缺失标记 unavailable |
| list_reliability_issues | MQ、ORDER（仅关联对象） | 有界查询既有可靠性状态，新增限定范围适配 |
| get_event_trace | MQ、ORDER（仅关联对象） | 按事件或关联业务对象获取脱敏证据，待新增 |
| get_queue_metrics | MQ | 仅白名单队列只读遥测，适配待建设；不可消费或管理队列 |
| preview_outbox_replay | MQ | 读取候选事件类型、状态、业务前提与指纹；待新增，不执行 |

P20 已实现的指标依据原需求与实际交易事务：

| 指标 | 数据来源 / 时间 / 单位 |
| --- | --- |
| `gift_orders_created`、`recharge_orders_created`、`seckill_orders_created` | 各订单表唯一 ID，`created_at`，笔；不是支付成功数 |
| `gift_gross_coins`、`gift_refund_coins`、`gift_net_coins` | 礼物订单及 `wallet_ledger` 中 `GIFT_REFUND` 正向记账时点；币，跨期净额可负 |
| `host_gross_income_coins`、`host_income_reversal_coins`、`host_net_income_coins` | 收益投影、带符号冲销各自记录时间；币，不等同人民币收益 |
| `recharge_paid_order_count`、`recharge_paid_fen` | 当前 PAID 充值单与原始 `payment.recharge.succeeded` 发生时间，订单去重，实付人民币分 |
| `seckill_paid_order_count`、`seckill_paid_gmv_fen` | 当前 PAID CNY 秒杀单与同事务原始 `seckill.entitlement.requested` 发生时间，订单去重，模拟成交人民币分 |
| `seckill_channel_refund_fen` | 已确认 CNY 渠道退款的确认时间；可含迟到或重复渠道支付退款，不能直接自 GMV 扣减 |

经营工具 filters 只接受 `from,to`，UTC Z 格式、半开区间、最长 31 天；返回一个聚合 item、按 UTC 日拆分的 series 和最多 10 名主播净收益排名（降序，同值按 ID）。任意当前 PAID 单缺对应原事件时，受影响支付数/额为 null，`complete=false`，附 `missingPaidEvents`，其他已知指标保留；保守规则可能受历史事件保留策略影响。UTC 日当前可用；北京时间经营自然日、房间排名和历史活跃指标待扩展，报告不能伪造。没有分母则比率不适用。实际 MySQL 验证及限制见 `agent-service/docs/P20.md`。

P21 订单诊断 filters：`kind` 为 gift/recharge/seckill；单个 `orderId` 或 1–20 个 `orderIds`，或 `from,to` 同样最长 31 天。窗口异常最多 20 个，截断 `complete=false`，需缩短时间窗；每类关联证据至多 100 条，截断不作确定性判断。关联证据包括订单状态、账本、退款、收益冲销、通知、库存预占、权益、原 outbox 事件及消费状态。禁止返回用户 ID、付款凭据或原始消息载荷。`POSSIBLE_DELIVERY` 不是确认根因；正常消息宽限采用 120 秒（礼物/权益），业务截止时间以权威订单/预占为准。实际 MySQL 验证及限制见 `agent-service/docs/P21.md`。

### P22 系统故障诊断

`get_system_snapshot` 接受 `{}`（当前单进程快照）、`{from,to}`（最长 31 天，实际仅可选本进程内存样本）或 `{roomId,sessionId,from,to}`（整秒、最长 30 分钟、现有本进程弹幕接受量计量器）。实时 DB readiness 是 `select 1`，不代表全服务健康；数据库积压计数有 1000 上限和 capped 标记，socket 与交易 HTTP outcome 是本进程累计计数，不是请求速率或 P95。可选采样默认关闭，最多 180 点（默认 10 秒一次），进程 epoch 不同意味着不同累计周期；样本缺失、重启、其他节点无法覆盖时保持 PARTIAL。无 CPU、历史日志、分布式全局可用性或送达率推断；不会执行系统操作。

### P23 消息和补偿诊断

- `list_reliability_issues`: `{kind}` 或 `{kind,from,to}`，kind=PUBLISH/CONSUMER，最多 20 条，不支持游标；孤儿消费失败可单列，不误称存在原事件。
- `get_event_trace`: `{eventId}` 或 `{aggregateId}`，最多 20 条；区分原 Outbox 发布、inbox 消费、消费尝试及补偿状态。无业务侧原始载荷、用户 ID 或错误文本。
- `get_queue_metrics`: `{}`；默认关闭。可由 Java 部署配置 `ls.agent.queue-telemetry.enabled=true` 对固定业务队列 `livestream.m2`、`livestream.m2.failed` 被动声明，返回 `ready_messages`（不含 unacked）、`consumers` 和逐队列 available；队列缺失或连接不可用不返回伪零。无任意队列名、消费、发布或管理权限；不能推断全部队列积压或吞吐。
- `preview_outbox_replay`: `{eventId}`；仅当原 `seckill.entitlement.requested` v1 与 PAID 业务快照相符，尚未存在权益/inbox、非 PENDING 且符合现有恢复条件时返回 ELIGIBLE 和 `preview_fingerprint`。不输出原始事件内容。多个候选或证据不完整时不生成草稿；一个明确目标时报告最多一个结构化 suggestion（action、eventId、eventType、previewFingerprint、reason）。消费记录不是业务结果；预览指纹不是执行授权。

### P30 跨域

`AUTO` 的跨域显式计划为 `{domains:[{domain,filters},...]}`；需 2–3 个唯一专业域，每个 filters 遵守对应规则，不嵌套计划。合并报告包含顶层 summary/evidence/metrics/limitations 和分域 `reports`，证据带域，指标保留单位及分域结构。每个尝试单域默认 12 次工具，跨域最多 30 次共享预算。失败分支标记 PARTIAL；同版本、同 grant 指纹和同计划的成功分支可恢复复用，不自动追加未知领域。
