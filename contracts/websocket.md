# M1 WebSocket protocol

`chat.message` 可附带 `reportProof`。浏览器提交举报时把凭证和原始消息字段交给举报接口。旧服务发出的无凭证弹幕仍可展示。凭证不会发给账号的其他管理接口。 [举报接口](m4.md#账号举报与礼物运营)

连接 `wss://<same-origin>/ws/v1`，以握手 Cookie 建立身份；未带 Cookie 为匿名，携带失效 Cookie 时服务端拒绝握手（401）；浏览器 JavaScript 无法读取失败的握手状态。服务端校验 Origin、连接频率、消息大小及存活时间；身份过期时关闭连接并要求重新鉴权。消息都是 UTF-8 JSON 文本，字段及类型见 `websocket.schema.json`，无未知字段；`requestId` 每个连接内唯一并用于响应关联。客户端不能选择用户身份。服务端不得信任客户端的房间权限、状态或在线数。

一个连接最多一个业务订阅。客户端先查询快照，再发送 `subscribe` 携带当前 LIVE 的 roomId 和 sessionId；成功以 `subscribed` 确认并开始该会话推送。`unsubscribe` 对当前订阅生效，`unsubscribed` 确认为旧订阅屏障：其后不会再向该连接发送旧会话业务消息。切房先 unsubscribe 并等待确认，再获取新房快照并 subscribe；断线视作取消全部订阅。未订阅时 unsubscribe 返回 `NOT_SUBSCRIBED`，重复 subscribe 或订阅时切房返回 `ALREADY_SUBSCRIBED`。进入离线或封停房间只展示快照，不订阅。发生关播/封停时服务端先停止该订阅的业务推送，发送一次 `room.closed`，随后解除订阅；客户端清除播放地址并重新获取快照。客户端按 roomId + sessionId 过滤在途消息。服务端检查当前直播 session，旧会话发言返回 `STALE_SESSION`，即使连接仍在；错误优先于未订阅检查。

`chat.send` 的 `clientMessageId` 供关联，不承诺幂等；断线后不要自动重发未知结果。服务端检查身份、当前会话、订阅、禁言、内容与频率，成功返回 `chat.accepted`，并向当前会话订阅者广播 `chat.message`（发送者也可收到）。确认只表示接收，不保证所有客户端送达；消息可丢弃、无需补发。拒绝只返回 `error`，不广播。文本必须按纯文本安全渲染。内容长度、用户/房间/连接限额可配置；测试 TC-04 设置每用户每秒 2 条和长度 5，实际生产值由实现配置并公开给测试。长度按 Unicode code point 计，空白文本无效；超过消息帧字节上限拒绝或关闭连接。接收确认和广播顺序不保证，客户端以 messageId 去重，不能从客户端 ID 推断权威身份。

客户端定期发 `ping`，服务端以相同 requestId 返回 `pong`；服务器按连接活动和超时回收断线，在线人数按用户去重。建议心跳 25 秒、超时 75 秒，实际配置需双方一致。连接丢失时页面展示断线，指数退避加抖动重连；重新握手验证身份、GET 当前快照，然后仅在 LIVE 时订阅快照的新 sessionId。普通弹幕不补发，交易状态由相应 HTTP API 查询。服务器可在过载或慢客户端时断开连接；客户端按同一恢复流程处理。

支持 gzip 的客户端可在握手时请求 `ls.chat-batch.v1`。协商成功后，服务端可用二进制帧发送 gzip 压缩的 UTF-8 JSON，解压结果为 `{"type":"chat.batch","items":[...]}`，含 2～64 条相同房间、相同直播会话的 `chat.message`。每条消息仍按原字段与 `messageId` 处理。确认、错误、关播、礼物及单条弹幕仍用文本帧。接收批次前后均校验本连接和当前订阅，避免解压期间切房后显示旧消息。未协商的客户端保持单条文本协议。

双实例启用 Redis 转发时，节点内的订阅集合按房间及直播会话分组。跨节点弹幕、关播、礼物和登出通过 Redis 广播，节点只投递给当前会话的本地订阅者。在线人数按两节点最近快照和本地集合去重，节点快照过期后从统计中移除。Redis 断开期间本地广播继续，普通跨节点弹幕可能丢失，交易仍以持久状态为准。

错误帧 `error` 总含 requestId、code、message，聊天请求额外回传 clientMessageId。稳定代码：`UNAUTHENTICATED`、`FORBIDDEN`、`MUTED`、`STALE_SESSION`、`NOT_SUBSCRIBED`、`ALREADY_SUBSCRIBED`、`RATE_LIMITED`、`INVALID_MESSAGE`、`INVALID_REQUEST`。无法解析 JSON 或缺少可关联 requestId 时服务器可直接关闭连接（1008），不得向其他连接广播。服务端可用 1008 关闭无效或过期身份，1013 表示过载；客户端不得无上限重试。

所有 `error` 均为对带 requestId 的客户端命令的关联回复；不发送无 requestId 的主动 error。身份过期、超载和无法关联的协议错误通过关闭连接及关闭码表达，关播/封停使用主动事件 `room.closed`。

曾以登录身份连接的浏览器遇到原因不明的重连失败时，先请求同源 `GET /api/v1/auth/session`。200 表示身份仍有效，按退避策略继续重连；401 表示无有效登录态，响应清除失效的 HttpOnly Cookie，客户端更新为未登录状态，可选择重新登录，或重新获取公开房间快照并以匿名身份建立连接和订阅。网络失败或 5xx 不代表已登出，应保留不确定状态并退避重试。首次匿名连接失败也按网络故障退避，不能从 WebSocket 错误推断认证结果。
