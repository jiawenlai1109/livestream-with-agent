# LiveStream 后端

Java 25、Spring Boot、MySQL 8、Flyway。单节点实现：账号、房间、直播会话和管理记录保存在数据库；登录凭据、匿名访客标识、连接和限流保存在进程内，重启会使 Cookie 失效并断开连接。不能通过增加实例实现共享会话或跨节点广播。流媒体由外部 SRS 提供，开播不创建或验证推流。

本地启动（先启动 MySQL 和 SRS，数据库为空并已创建）：

```powershell
$env:LS_DB_URL='jdbc:mysql://localhost:23306/livestream?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC'
$env:LS_DB_USER='livestream'
$env:LS_DB_PASSWORD='local-password'
$env:LS_ORIGIN='http://localhost:5173'
$env:LS_COOKIE_SECURE='false' # 仅本机 HTTP；TLS 环境保持 true
$env:LS_SEED_ENABLED='true'
$env:LS_SEED_HOST_USERNAME='host'
$env:LS_SEED_HOST_PASSWORD='local-host-password'
$env:LS_SEED_OPERATOR_USERNAME='ops'
$env:LS_SEED_OPERATOR_PASSWORD='local-ops-password'
./scripts/maven.ps1 -pl backend spring-boot:run
```

启动后删除当前 shell 的 `LS_SEED_*`，以免后续启动重复使用。种子仅创建不存在的账号；已存在且角色不同则启动失败，不会提升已有注册账号。种子仅供隔离开发环境使用，密码应更换。公开注册只创建 VIEWER。Flyway 自动迁移，账号密码使用 SHA-256 预处理后 BCrypt。建议通过同源代理转发 `/api` 和 `/ws`，`LS_ORIGIN` 必须精确匹配浏览器外部源（包括端口）；不能依赖未经信任的转发头。默认 Secure Cookie，开发 HTTP 例外必须显式设置。

`LS_PLAYBACK_BASE` 默认为 `http://localhost:8088/live/`，播放地址为该前缀加 `<roomId>.m3u8`，推流名须与房间 ID 一致。默认聊天每用户每秒 5 条、最多 200 Unicode code points，可通过 `LS_CHAT_LIMIT`、`LS_CHAT_LENGTH` 改为 TC-04 的 2 和 5；连接活动超时默认 75 秒（`LS_SOCKET_TIMEOUT_SECONDS`），回收每 5 秒执行；同一账号连接按账号去重，匿名访客在当前进程内以服务端签发 Cookie 去重。单机上限 10000 连接，每连接最多 10000 个不同 requestId；帧上限 8192 字节。握手及登录/注册分别按直连 IP 每分钟最多 60 次，部署在反向代理后会共享代理地址，需配合网关的可信客户端限流。每连接发送队列默认 128 帧（`LS_SOCKET_QUEUE_CAPACITY`），有独立虚拟线程顺序发送；队列溢出或发送失败只关闭该连接。慢客户端会丢失排队消息并须重连，消息不补发。业务状态锁仍串行处理入队及广播，尚未进行容量测试。

运行 `./scripts/maven.ps1 -pl backend -am verify`；测试使用 H2 和模拟 WebSocket，不能替代真实 MySQL、SRS 和双浏览器的验收。

## M2 钱包与可靠消息

Flyway 从 V2 创建 Outbox，从 V3 创建钱包、流水、礼物、充值单与支付记录。钱包与交易接口见 [M2 契约](../contracts/m2.md)。新的本地数据库包含单价 80 币的示例礼物 `rose`。

模拟支付渠道通过部署环境设置 `LS_PAYMENT_SECRET`，使用相同密钥对通知的原始 UTF-8 JSON 字节计算 HMAC-SHA-256。密钥为空时回调拒绝认证。充值单使用保存的实付金额、币种和到账币数，支付窗口最长 15 分钟。

V4 接入每日五折券和注册八折券。五折券按北京时间日批次领取，创建充值单时预占，支付成功时随账务变更一同核销。订单和券的默认截止口径见 [M2 契约](../contracts/m2.md)。本地演示可显式设置 `LS_SIM_PAYMENT_ENABLED=true`，已登录的订单所有者可以从 Web 钱包模拟付款。渠道签名密钥只留在服务端。

默认保留待投递事件。运行收益投影及直播礼物帧的完整链路需要启用 [RabbitMQ 本地配置](../infra/rabbitmq.md)。
