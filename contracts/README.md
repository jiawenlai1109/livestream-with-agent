# P01 首版直播接口契约

这是 P10 与 P11 的 M1 接口基线，对应需求 v1.02。`openapi.json` 定义 OpenAPI 3.1 HTTP 契约，`websocket.schema.json` 定义 JSON Schema 2020-12 帧，`websocket.md` 说明时序和状态，`fixtures.json` 提供可独立读取的合成 mock 数据。`python contracts/validate.py` 可在本机复查引用、样例形状和关键场景。交付时使用标准验证器复核了 OpenAPI、WebSocket Schema、12 个 HTTP 样例和 30 个 WebSocket 帧。真实双浏览器验收由 P10 与 P11 联调执行。

M2 的钱包、优惠券和可靠消息使用 [M2 契约](m2.md)及 [M2 样例](m2-fixtures.json)，对应需求 v1.03。

M3 的秒杀、订单与权益使用 [C3 契约及样例](m3.md)，对应需求 v1.04。

P40 的补偿、重放、打赏退款及运营入口见 [M4 契约](m4.md)。

## 接入及状态

部署建议 Web、API 与 WebSocket 同源，生产 HTTPS/WSS；开发代理须将 `/api` 和 `/ws` 转发到后端。账号会话采用不透明 `LS_SESSION` Cookie；登录、注册成功设置 `HttpOnly; Secure; SameSite=Lax; Path=/`，退出使其失效并清除 Cookie；`GET /api/v1/auth/session` 返回 401 时也发送清除 Cookie 的 `Set-Cookie`（原 Cookie 同域、同 Path，`Max-Age=0`），以便恢复匿名访问。Cookie 是认证凭据而不是直播会话 ID；所有 HTTP 状态变更请求（包括注册和登录）须检查 Origin 与外部请求的 scheme、host、port 精确同源，缺失或不匹配时返回 403；代理须由可信配置提供外部源，不能信任任意转发头，WebSocket 握手校验 Origin，不能接受 URL 中的凭据。开发环境如 HTTP 必须明确采用本地安全例外；测试和生产使用 TLS。过期 Cookie 的 HTTP 写请求返回 401。匿名允许查询开放房间和订阅观看，但不可发言；已登录账号角色不等于拥有任意房间，主播须为房主，运营须有相应授权。服务端对每次订阅、发言和管理操作重新校验身份与对象权限。

`GET /api/v1/rooms/{roomId}` 返回当前权威快照和播放地址。`LIVE` 时 `sessionId`、`playbackUrl` 非空；`OFFLINE` 或 `SUSPENDED` 时均为空。封停房间的快照可显示受限状态但不提供播放地址。不存在返回 404。直播 session ID 每次开播新建，旧 ID 永不复用。播放 URL 是流媒体层可消费的绝对 URL，具体协议和 SRS 映射由 P10/P11 联调；不得假设示例 `.m3u8` 可在所有浏览器原生播放。`onlineCount` 为按用户去重的近似数；匿名连接按服务端匿名访客标识去重，不能由客户端提交人数。会话心跳失效后回收。

创建、编辑、开播和关播限房主；开播请求 `{}`，测试流由服务器配置，客户端不传推流密钥。重复开播、关播旧 session 以 409 `STATE_CONFLICT` 拒绝。禁言有到期时间与理由，房主可管理自己房间，授权运营可管理；解除禁言使用 DELETE。运营授权可封停/解封，封停立即结束直播并停止业务推送；解封后为 OFFLINE，必须重新开播。管理动作服务端记录操作者、目标、理由（封停请求提供 reason）及结果。注册成功是稳定账号 ID 产生的时点，注册发券事件由后续工作包确定；本契约不假设注册即发券成功。

所有 HTTP 错误形如 `{"code":"FORBIDDEN","message":"Forbidden","requestId":"http-1"}`。400 `INVALID_REQUEST`，401 `UNAUTHENTICATED`，403 `FORBIDDEN`，404 `NOT_FOUND`，409 `STATE_CONFLICT`，429 `RATE_LIMITED`；服务端可返回 500 `INTERNAL_ERROR`。不得把客户端提供的用户 ID 当成当前身份。账号密码规则为 M1 暂定：用户名 3–32、密码 8–128 字符；重复账号 409，密码错误统一 401。`RoomInput` 的 PATCH 是完整替换标题和封面（允许封面 null），不是部分合并。时间均为 RFC 3339 UTC 或带偏移量时间戳；ID 均为不透明字符串。

## 用例及验证

- TC-01 / AC-01：fixtures 的 enter R1、switch R2 与 `TC-01 switch`；P10 必须验证 B 在 R1 发送后 A 不再收到旧房消息。
- TC-02 / AC-01：`TC-02 reconnect and stopped` 加 stopped 快照；实际测试还须记录在线数、回收时限和事件顺序。
- TC-03 / AC-01：`TC-03 denial`、unauthorized moderation；分别建立匿名、被禁言及无权限用户上下文，拒绝不得广播或更改房间状态。
- TC-04：`TC-04 2 per second; length limit 5` 是专用测试配置，不是生产默认；隔离长度测试的配额。核对收到、拒绝、广播计数及刷新后的成功。

验收依赖 P10 提供真实认证、房间数据、流媒体地址、服务器限流和在线数，P11 实现实际播放器及退避重连；样例本身不证明端到端通过。需共同确认 Cookie/CSRF、匿名在线去重、播放协议与过期时间、限流和消息长度默认值、心跳与回收超时、聊天重复提交策略。样例域名不可用作真实媒体服务。
