# LiveStream 工程底座

使用 JDK 25、Maven Wrapper 和 Vue 3。所有下载和构建产物留在工作区；首次构建需要访问 Maven Central、Node.js 和 npm registry。

## 本地准备与构建（PowerShell）

将本机 JDK 25 根路径写入项目的忽略文件，例如：

```powershell
New-Item -ItemType Directory -Force .local | Out-Null
Set-Content -Encoding utf8 .local/jdk-home.txt 'D:\java学习\Java25'
./scripts/maven.ps1 -v
./scripts/maven.ps1 -pl backend -am verify
./scripts/maven.ps1 -Pweb verify
./scripts/maven.ps1 -Pintegration verify
```

需要代理时，可在被忽略的 `.local/maven/settings.xml` 中配置 Maven 代理，并在构建命令中加入 `-s .local/maven/settings.xml`；frontend-maven-plugin 使用 Maven 代理设置下载 Node。

脚本执行期间设置 JAVA_HOME 和 MAVEN_USER_HOME，结束后恢复调用者的值和工作目录。Maven 发行包、依赖与插件位于 `.local/maven`，前端 Node/npm 和缓存位于 `.local/node`、`.local/npm-cache`。`integration` profile 运行 Failsafe；真实 RabbitMQ 故障测试的环境变量见 [RabbitMQ 本地配置](infra/rabbitmq.md)。启动后端用 `./scripts/maven.ps1 -pl backend spring-boot:run`。前端开发可先执行 `-Pweb verify` 安装依赖，再在 `web/` 运行 `../.local/node/node.exe ../.local/node/node_modules/npm/bin/npm-cli.js run dev`。Vite 将 `/api` 和 `/ws` 代理到本地后端 8080 端口。

## MySQL 与 SRS

启动 Docker Desktop，然后在项目根目录运行：

```powershell
docker compose -p livestream-dev -f infra/compose.yaml up -d
docker compose -p livestream-dev -f infra/compose.yaml ps
docker compose -p livestream-dev -f infra/compose.yaml down
```

MySQL 默认 3306，SRS 的 RTMP、HTTP 和 API 默认分别为 1935、8088、1985。可通过 `MYSQL_PORT`、`SRS_RTMP_PORT`、`SRS_HTTP_PORT`、`SRS_API_PORT` 环境变量避开冲突。不同工作目录或 CI 作业应使用不同的 `-p` 项目名及宿主端口，以隔离网络和数据卷。默认密码只用于本地开发，可设置 `MYSQL_ROOT_PASSWORD` 和 `MYSQL_PASSWORD`；不要提交密码。`down` 保留 MySQL 数据卷，确需清理时可使用 `down -v`。

## M3 秒杀本地联调

秒杀使用 MySQL 和 RabbitMQ。启动 MySQL 后，按 [RabbitMQ 本地配置](infra/rabbitmq.md) 启用 `LS_MESSAGING_ENABLED`。要从 Web 演示模拟付款，在启动后端前设置 `LS_PAYMENT_SECRET` 和 `LS_SIM_PAYMENT_ENABLED=true`。使用本地运营账号配置、发布和暂停活动，操作与状态见 [C3 契约](contracts/m3.md)。

Redis 默认关闭。启动可选的公开活动缓存和跨实例入口限流：

```powershell
docker compose -p livestream-redis -f infra/compose.redis.yaml up -d
$env:LS_CAMPAIGN_REDIS_ENABLED='true'
```

Redis 默认监听回环地址的 16379。更改端口时将 Compose 的 `REDIS_PORT` 和后端的 `LS_CAMPAIGN_REDIS_PORT` 设为同一值。Redis 不可用时，公开活动读 MySQL，入口切换到单实例限流。库存和一次资格由 MySQL 事务裁决。

## M4 运营联调

登录运营账号后打开直播页的「可靠性与运营」。退款演示需要两个账号。运营申请和执行，另一位管理员审批。本地开启 `LS_SEED_ENABLED` 时，可同时提供 `LS_SEED_ADMIN_USERNAME` 与 `LS_SEED_ADMIN_PASSWORD` 初始化临时管理员。接口、审计与重放口径见 [M4 契约](contracts/m4.md)。

「社区与礼物运营」提供举报队列和礼物定价、上下架。管理员可额外查看「账号与角色」，调整账号权限或停用账号。观众登录后可从其他人发送的弹幕提交举报，运营在队列查看证据、驳回或执行限时房间禁言。 [运营接口](contracts/m4.md#账号举报与礼物运营)

应用升级到 V7 后，旧进程内会话需要重新登录一次。新会话使用同一 MySQL 的多个实例可以共享，Cookie 和 WebSocket 地址保持原有用法。

### 房间生命周期迁移

升级至 V10/V11 前，先停止旧应用节点对房间状态的写入，并在目标库检查未结束会话与房间指针。以下查询均应返回零行。若发现历史冲突，按房间核实应保留的会话和实际结束时间，再运行迁移。V10 添加活动房间生成列，V11 为其建立唯一索引。两个版本分别记录迁移结果，已有会话记录由人工核对后处理。

```sql
SELECT room_id, COUNT(*) AS active_count
FROM live_sessions
WHERE ended_at IS NULL
GROUP BY room_id
HAVING COUNT(*) > 1;

SELECT r.id, r.status, r.session_id, l.id AS active_session_id
FROM rooms r
LEFT JOIN live_sessions l ON l.room_id = r.id AND l.ended_at IS NULL
WHERE (r.status = 'LIVE' AND (r.session_id IS NULL OR l.id IS NULL OR r.session_id <> l.id))
   OR (r.status <> 'LIVE' AND (r.session_id IS NOT NULL OR l.id IS NOT NULL));
```

## P50 多实例压测

两个应用实例使用同一 MySQL、RabbitMQ 和 Redis。设置 `LS_CAMPAIGN_REDIS_ENABLED=true` 与 `LS_SOCKET_REDIS_ENABLED=true`，两个应用填写同一个 `LS_SOCKET_VISITOR_SECRET`，供匿名访客标识跨节点去重。压测环境可通过 `LS_SOCKET_HANDSHAKES_PER_MINUTE` 提高单 IP 建连上限，集中压测结束后恢复正常部署的限额。`GET /api/v1/ops/load-metrics` 供授权运营查看各节点连接、弹幕扇出和丢弃、交易状态码，以及数据库队列和库存计数。弹幕送达使用各节点 [按房间和时间窗口统计的接受数](contracts/m4.md#节点弹幕计量)，发送端确认另行记录。压测机需配置测试运营账号，发压前检查两端系统时钟。

在专用 Compose 项目 `livestream-p50-review` 中启动测试依赖，后端监听回环地址的 18086、18087，并启用模拟支付和本地运营账户。以下命令使用项目自带的 Node 24。测试账户与余额只写入 P50 隔离数据库。`P50_MYSQL_DATABASE` 可指定 `livestream_p50_` 开头的隔离库，并与两个 JVM 的 `LS_DB_URL` 对齐。

```powershell
New-Item -ItemType Directory -Force .local/p50-review | Out-Null
./.local/node/node.exe scripts/p50-fixture.mjs .local/p50-review/fixture.json
./.local/node/node.exe scripts/p50-sockets.mjs run .local/p50-review/fixture.json .local/p50-review/ws.json
./.local/node/node.exe scripts/p50-transactions.mjs .local/p50-review/fixture.json .local/p50-review
```

连接脚本默认保持 1,800 秒，前段以 1,000 条/秒发送 600 秒弹幕。交易脚本默认运行 600 秒打赏和 10 秒秒杀，随后中断且恢复专用 RabbitMQ 并复核对账。要在保持连接期间测试交易容量，给交易脚本增加 `capacity` 参数，等连接测试结束后运行无参数模式收口。打赏已完成但在排空阶段超时，可用 `remaining` 继续原证据目录与数据库。设置 `P50_APP_A_PID` 时，故障阶段会停止本机指定的隔离实例 A。

独立验收时，在应用主机用 `P50_NODE_A`、`P50_NODE_B` 和 `P50_ORIGIN` 生成与测试网络匹配的 fixture。将 fixture 和压测脚本复制到获准的压测机。压测机运行 `p50-sockets.mjs run` 和交易脚本的 `gift-traffic`。秒杀由应用主机运行 `sale-prepare`，压测机拿到 `sale-campaign.json` 后立即运行 `sale-traffic`，再把 `sale-entry.json` 交回应用主机运行 `sale-settle`。秒杀可用 `P50_SALE_IN_FLIGHT` 调整压测器在途上限。报告分别记录计划请求、创建请求和发压窗内写入连接的请求，后者仍以服务端响应与日志交叉核对。

只有应用主机运行 `faults`，核对隔离 MySQL、停止和恢复隔离 RabbitMQ，并按 `P50_APP_A_PID` 停止本次启动的节点 A。MySQL 核对和 RabbitMQ 故障注入通过 `P50_DOCKER_CONTEXT` 访问命名固定的隔离容器。压测机只需要访问应用的两个端口。fixture 含测试会话，运行后移出压测机的临时目录。保存两端日志与对账证据后，停止本次的应用和测试容器。实际配置与结果见 [工程记录](LiveStream-工程问题与项目讲解.md)。
