# LiveStream 完整运行流程图

从房主开播、游客观看，到用户充值、打赏、秒杀，再到后台补偿。按代码里的组件和接口画，HTTP 路径统一省略 `/api/v1` 前缀。

## 总图 · 浏览器、后端和依赖怎么连

```mermaid
flowchart TB
    OBS["主播的 OBS"] -->|"RTMP 音视频<br/>推流名为 roomId"| Media["SRS 流媒体服务"]
    Media -->|"HLS 播放清单与分片"| Browser["浏览器 · Vue 页面与播放器"]
    Browser <-->|"HTTP 请求／响应<br/>WebSocket 命令／推送"| App["Spring Boot 应用<br/>HTTP 接口、SocketHub<br/>业务模块、后台任务"]
    App <-->|"JDBC 事务与查询<br/>账户、账务、订单、库存"| DB[("MySQL · 持久化状态")]
    App <-->|"发布和分发业务事件<br/>发布确认、消费 ACK"| MQ["RabbitMQ · 可靠异步事件"]
    App <-.->|"可选 · 活动缓存与限流<br/>跨节点房间广播、在线快照"| Redis[("Redis · 实时协作")]
    classDef web fill:#e8f2ff,stroke:#3567a9,color:#142e50
    classDef media fill:#dbf5ef,stroke:#267b68,color:#123f37
    classDef backend fill:#eee9fb,stroke:#684d9c,color:#38215d
    classDef data fill:#fff2d7,stroke:#9b681e,color:#543a12
    class Browser web
    class OBS,Media media
    class App backend
    class DB,MQ,Redis data
```

本地开发时，Docker Compose 启动依赖，后启动 Spring Boot 和 Vue。Vue 开发服务器把 `/api`、`/ws` 代理给后端，播放器按 `playbackUrl` 直接连 SRS。Flyway 在后端启动时更新 MySQL 表结构。Outbox 投递器、RabbitMQ 消费者和补偿任务都在 Spring Boot 进程里运行。

**读图顺序**　先看房间如何产生 `roomId` 和 `sessionId`，再看同一组 ID 怎样限定视频、弹幕和礼物。交易部分沿 `Idempotency-Key → 订单或预占 ID → eventId` 定位每一步。

[本地启停](LiveStream-本地启动与关闭.md) · [Web 代理配置](web/vite.config.ts) · [Compose 配置](infra/compose.yaml) · [需求 v1.04](LiveStream-需求规格说明书.md)

## 1 · 登录、开播和游客观看

```mermaid
sequenceDiagram
    participant H as 主播页面或 OBS
    participant V as 观众浏览器
    participant A as Spring Boot · Api
    participant D as MySQL
    participant S as SRS
    opt 登录或注册
        V->>A: POST /auth/login 或 /auth/register，用户名和密码
        A->>D: 校验密码摘要，或创建账号与注册八折券
        A->>D: 保存会话令牌摘要、用户和过期时间
        A-->>V: Set-Cookie LS_SESSION，返回账号角色
    end
    H->>A: POST /rooms，房主 Cookie、标题和封面
    A->>D: 新建 OFFLINE 房间
    A-->>H: 返回 roomId
    H->>A: POST /rooms/{roomId}/live-sessions
    A->>D: 同事务创建 live_sessions，把房间改为 LIVE
    A-->>H: 返回 sessionId 和播放地址
    H->>S: OBS 发送 RTMP 音视频，串流密钥为 roomId
    V->>A: GET /rooms/{roomId}，游客也能请求
    A->>D: 读取房间和当前直播会话
    A-->>V: 房间状态、sessionId、playbackUrl、近似在线人数
    V->>S: 请求 /live/{roomId}.m3u8 和分片
    S-->>V: 返回 HLS 数据，由浏览器播放器解码
    H->>A: DELETE /rooms/{roomId}/live-sessions/{sessionId}
    A->>D: 关闭直播会话，把房间改为 OFFLINE
    A-->>V: 通过 SocketHub 发送 room.closed，页面清除播放器
```

`roomId` 标识长期存在的房间。每次开播产生新的 `sessionId`，切房、关播和重开都用它隔离旧消息。主播的页面操作改变业务状态，OBS 的推流操作提供实际视频。房间状态为 LIVE 后，还需要 OBS 发来视频分片才能播放。游客可观看，发弹幕、打赏、充值与秒杀都须登录。

[房间与鉴权接口](backend/src/main/java/cn/livestream/Api.java) · [前端播放器](web/src/App.vue)

## 2 · WebSocket 订阅、弹幕和断线恢复

```mermaid
sequenceDiagram
    participant U as 浏览器 A
    participant W as SocketHub A
    participant D as MySQL
    participant R as Redis · 可选
    participant B as SocketHub B
    participant V as 房间内其他浏览器
    U->>W: 握手 /ws/v1，带 Origin 与可选 LS_SESSION
    W->>D: 校验已登录会话的令牌摘要与到期时间
    U->>W: subscribe，带 roomId 和 sessionId
    W->>D: 核对房间当前 LIVE 会话
    W-->>U: subscribed，登记本节点的订阅
    U->>W: chat.send，带 requestId、clientMessageId 和文本
    W->>D: 核对登录态、当前会话、房间禁言
    alt 内容及频率通过
        W-->>U: chat.accepted，表示服务端已接受
        W-->>V: 给本节点同房间同会话订阅者发送 chat.message
        opt 多实例启用 Redis
            W->>R: 发布带房间与会话的弹幕事件
            R-->>B: 分发跨节点事件
            B-->>V: 给节点 B 的本地订阅者发送弹幕
        end
    else 校验失败
        W-->>U: error，带 requestId 与业务错误码
    end
    U->>W: ping 维持连接活动
    W-->>U: pong
```

- **切房**　浏览器先发 `unsubscribe`，等 `unsubscribed` 后查询新房间快照，再订阅新会话。关播或运营封停时，后端发送 `room.closed` 并解除订阅。
- **断线**　浏览器退避重连，检查登录态并重新查询房间，再订阅仍在直播的会话。在线人数使用活跃连接与心跳去重；双节点启用 Redis 时合并近期在线快照。
- **高负载**　每个 WebSocket 有独立有界发送队列。协商 `ls.chat-batch.v1` 后，可把同会话的弹幕合为 gzip 批次。高峰可以丢弃普通弹幕，慢连接由服务端关闭。订单状态由 HTTP 查询恢复。

[WebSocket 契约](contracts/websocket.md) · [SocketHub](backend/src/main/java/cn/livestream/SocketHub.java) · [Redis 跨节点转发](backend/src/main/java/cn/livestream/SocketCluster.java)

## 3 · 领券、充值和加入钱包余额

```mermaid
sequenceDiagram
    participant U as 浏览器 · 钱包面板
    participant C as Spring Boot · CouponService
    participant T as Spring Boot · TradeApi / TradeService
    participant D as MySQL
    participant P as 模拟支付渠道
    C->>D: 北京时间零点准备当日 100 张五折券
    U->>C: POST /coupons/daily/claim，带登录 Cookie
    C->>D: 原子校验当日库存和每人一张，登记领取
    C-->>U: 返回可用券及到期时间
    U->>T: POST /recharges/quote，原价（人民币分）与可选 couponId
    T-->>U: 返回减免、实付、到账币数
    U->>T: POST /recharges，原价、券 ID 与 Idempotency-Key
    T->>D: 同事务写 PENDING_PAYMENT 订单和金额快照，预占券
    T-->>U: 返回 orderId、应付金额与 payBy
    alt 页面点击模拟付款
        U->>T: POST /recharges/{orderId}/simulate-payment
        Note over T: 校验订单归属，在后端内部生成模拟流水
    else 渠道通知
        P->>T: POST /payments/simulated/notifications，签名和支付数据
        Note over T: 验签并核对渠道流水、金额、币种、订单和期限
    end
    T->>D: 同事务登记支付，订单 PAID、核销券、加余额、写流水与 Outbox
    D-->>T: 提交成功
    T-->>U: 页面付款返回状态，通知路径由页面另行查单
    U->>T: GET /wallet 与 GET /recharges/{orderId}
    T-->>U: 返回提交后的余额和充值状态
```

每天的五折券按北京时间当天有效，减免最多 50 元，充值按原价发币。例如 120 元充值用券后实付 70 元，到账 1,200 币。充值关闭时释放券占用，券如果已过期则转为过期。`payment.recharge.succeeded` 通过 Outbox 发送用于记录后续消费，**加余额已经在支付事务中完成**。同键同参复用订单，重复支付通知按渠道流水归并。

[钱包与优惠券契约](contracts/m2.md) · [交易与支付实现](backend/src/main/java/cn/livestream/Trade.java) · [优惠券实现](backend/src/main/java/cn/livestream/Coupon.java)

## 4 · 打赏扣款、主播收益和礼物动画

```mermaid
sequenceDiagram
    participant U as 观众 · 钱包面板
    participant T as Spring Boot · TradeService
    participant D as MySQL
    participant R as OutboxRelay
    participant Q as RabbitMQ
    participant C as OutboxConsumer / GiftSentHandler
    participant W as SocketHub
    U->>T: POST /gifts，roomId、sessionId、礼物、数量、价格版本与幂等键
    T->>D: 核对直播会话和价格，锁定发送者并检查余额
    T->>D: 同事务扣余额、写打赏单、钱包流水和 gift.sent Outbox
    D-->>T: 交易已提交
    T-->>U: HTTP 201，orderId、金额和余额
    R->>D: 读取并领取 PENDING 事件
    R->>Q: 发布 gift.sent，载荷含订单、主播、房间、会话与币数
    Q-->>R: 发布确认
    R->>D: 已确认且可路由时标为 SENT
    Q->>C: 把 gift.sent 交给某个消费者
    C->>D: 同事务用 eventId 去重，按 orderId 记录主播收益
    D-->>C: 收益事务提交
    C->>W: afterCommit 发 gift.display，带 eventId、roomId 和 sessionId
    W-->>U: 向同会话订阅者推送，页面按 eventId 去重后展示
    C-->>Q: ACK 确认消费
```

页面拿到 201 时，打赏订单和扣款已经成立。主播收益、房间礼物动画异步处理。`gift.display` 只在直播会话仍匹配、礼物未退款且事件还在 30 秒展示时效内时推送。补发过期消息仍可完成收益入账。启用 Redis 转发时，消费所在节点通过 Redis 把礼物帧交给其他节点的同会话订阅者。

例如观众用上一节充值得到的 1,200 币送一朵 80 币的玫瑰，`wallet_ledger` 追加一条 −80，订单回执显示余额 1,120。`gift.sent` 消费成功后，`anchor_income` 用同一个 `orderId` 记录主播的 80 币收益。页面动画使用 `eventId` 防止重复播放。观众查 `/gifts/{orderId}`，主播查 `/anchor/income`。

[打赏端点与收益处理器](backend/src/main/java/cn/livestream/Trade.java) · [礼物前端去重](web/src/controller.ts) · [投递与消费边界](contracts/m2.md)

## 5 · 秒杀申请、异步建单和权益发放

```mermaid
sequenceDiagram
    participant U as 观众或运营 · Vue 页面
    participant A as Spring Boot · CampaignService
    participant D as MySQL
    participant R as Spring Boot · OutboxRelay
    participant Q as RabbitMQ
    participant S as 秒杀事件处理器 / SeckillService
    U->>A: 运营创建并发布活动，时间、价格、权益和总库存
    A->>D: 写入活动和可用库存
    U->>A: 观众 GET /campaigns，读取已发布活动
    A-->>U: 返回活动状态、时间和价格，可选 Redis 缓存
    U->>A: POST /campaigns/{id}/attempts<br/>Cookie 和 Idempotency-Key
    Note over A: 校验登录、限流、活动时间和已有资格
    A->>D: 同事务减可用库存、记一次资格、建 RESERVED 预占、写 Outbox
    D-->>A: 提交后确认已预占
    A-->>U: 202 QUEUED，attemptId、reservationId、reserveBy
    R->>D: 扫描读取预占 Outbox
    R->>Q: 发布 seckill.reservation.created，带 reservationId
    Q->>S: 分发给预占事件处理器
    S->>D: 锁预占，按 reservationId 唯一建单，预占改 ORDERED
    U->>A: GET /campaigns/{id}/attempts/{attemptId}<br/>查询排队结果
    A-->>U: ORDER_CREATED 与 orderId
    U->>S: GET /seckill/orders/{orderId}，读取 PENDING_PAYMENT 和 payBy
    U->>S: POST /seckill/orders/{orderId}/simulate-payment
    S->>D: 截止前确认支付，订单 PAID，预占 CONSUMED，写权益 Outbox
    R->>D: 扫描读取权益 Outbox
    R->>Q: 发布 seckill.entitlement.requested，带 orderId
    Q->>S: 分发给权益事件处理器
    S->>D: 按 orderId 唯一写数字权益
    U->>S: GET /seckill/orders/{orderId} 查支付与权益
    S-->>U: PAID 与 entitlementId，异步完成前权益 ID 为空
```

Redis 开启时可缓存公开活动并承担分布式入口限流。Redis 不可用时由 MySQL 提供活动读、节点内限流继续工作。活动、库存和一次资格的裁决在 MySQL。`campaign_reservations` 上的「活动 + 用户」唯一键保护每账号每活动一次成功预占。成功用掉资格，超时释放只归还库存。售罄或限流等未预占成功的请求保留资格。页面遇到回执不明，按原 `attemptId` 查询或复用原幂等键。

[C3 契约](contracts/m3.md) · [预占与运营活动](backend/src/main/java/cn/livestream/Campaign.java) · [订单、支付与权益](backend/src/main/java/cn/livestream/Seckill.java) · [前端秒杀流程](web/src/SalePanel.vue)

## 6 · 秒杀截止、回收与迟到支付

```mermaid
flowchart TB
    A["MySQL · 预占 RESERVED<br/>建单截止为预占后 2 分钟与活动结束的较早值"]
    B{"消费者在截止前拿到预占锁？"}
    C["SeckillService · 建待付款订单<br/>预占改为 ORDERED"]
    D{"当前支付状态与截止时间"}
    E["订单 PAID，预占 CONSUMED<br/>Outbox 触发幂等发权益"]
    F["关单扫描 · 查模拟渠道结果<br/>未知时等待至付款截止后最多 5 分钟，且不晚于活动结束"]
    G["MySQL · 预占改 RELEASED，归还可用库存<br/>有订单时同事务改 CLOSED，保留资格记录"]
    H["晚到的有效成功通知<br/>保存渠道流水，登记幂等退款任务"]
    A --> B
    B -->|"是"| C
    B -->|"超期未落单"| G
    C --> D
    D -->|"截止前确认成功"| E
    D -->|"到期且未支付，或活动已结束"| G
    D -->|"到期且渠道结果未知，活动仍有效"| F
    F -->|"达到复核上限，仍无法确认时留人工记录"| G
    F -->|"确认未支付"| G
    F -->|"到期后查到有效成功，先关单释放"| H
    G -->|"关单后收到有效成功流水"| H
```

付款截止取建单后 15 分钟与活动结束的较早值。暂停只拦住新的申请，已有预占和订单继续按原期限履行。活动结束即拒绝新增、建单和未付款单的新支付，后台随后收口状态。支付与关单始终先锁预占再锁订单。库存关系始终为 `可用库存 + 有效预占 + 已核销库存 = 已发布库存`。

[截止和退款规则](contracts/m3.md) · [定时关单与退款任务](backend/src/main/java/cn/livestream/Seckill.java)

## 7 · Outbox、重放、对账和运营退款

```mermaid
flowchart TB
    U["HTTP 交易 · 扣款、支付或库存变更"]
    X[("MySQL · 业务状态与 outbox_events 同事务提交")]
    R["Spring Boot · OutboxRelay 扫描 PENDING 并领租约"]
    Q["RabbitMQ · livestream.events → livestream.m2"]
    C["Spring Boot · OutboxConsumer 按 eventId 去重"]
    D[("MySQL · outbox_inbox 与业务处理结果同事务提交")]
    M["运营后台 · 查投递失败、死信、补偿、审计"]
    J["DeliveryRecovery · 核对已发送且超宽限期无消费记录"]
    K["Reconciliation · 查余额、支付、库存、主播净收益差异"]
    U --> X --> R
    R -->|"JSON 信封，路由键为事件类型"| Q
    Q -->|"投递"| C
    Q -.->|"Broker 确认后 Relay 标 SENT"| R
    C --> D
    D -.->|"事务提交"| C
    C -.->|"提交后的操作完成，再 ACK"| Q
    R -.->|"发布失败退避，8 次后标 DEAD"| M
    C -.->|"处理失败退避，第 5 次转死信"| M
    X --> J
    J -.->|"同一 eventId 补发；超上限转人工"| X
    M -.->|"授权重放原事件并留审计"| X
    D --> K -->|"保存差异，供认领与复查"| M
```

**为什么同时有 Outbox 和 RabbitMQ**　业务记录与待发送事件共用一个 MySQL 事务。即使 MQ 暂停，下一轮 Relay 还可以读取原事件。RabbitMQ 的发布确认表示消息已到达代理。消费者提交结果后才确认消费，重复投递靠 `outbox_inbox.event_id` 与订单唯一约束去重。钱包余额、订单和库存从 MySQL 查询。

**运营退款**　运营通过 `/ops/gift-refunds/{orderId}/request` 提交整笔退款，另一名管理员批准，运营再执行。`GiftRefundService` 在一个事务里按原订单锁定并核对扣款，追加 `GIFT_REFUND` 流水、退回余额、更新退款状态、冲销已登记的主播收益，写 `gift.refunded` Outbox 和审计。退款事件消费者核对最终状态，使迟到的旧礼物消息不会重复入账。秒杀的渠道退款则按渠道支付流水追踪。

**故障定位**　用订单或预占 ID 找 `aggregateId`，再查 `outbox_events.event_id` 的投递状态、`outbox_inbox` 的消费结果、失败次数与补偿任务。运营接口 `/ops/alerts` 和 `/ops/reliability/{kind}` 读取已持久化的异常，`/ops/load-metrics` 查看连接、交易状态码、库存和积压。节点退出后，新的后端通过 MySQL 的会话摘要恢复登录，浏览器重新取房间快照和订阅。

[Outbox 投递](backend/src/main/java/cn/livestream/outbox/OutboxRelay.java) · [消费者去重与 ACK](backend/src/main/java/cn/livestream/outbox/OutboxConsumer.java) · [补发扫描](backend/src/main/java/cn/livestream/DeliveryRecovery.java) · [对账](backend/src/main/java/cn/livestream/Reconciliation.java) · [运营契约](contracts/m4.md)
