# LiveStream 本地启动与关闭（Windows PowerShell）

已有本机配置时，日常只需要运行前两节。Redis、首次构建、健康检查和 Docker 故障处理都放在后面，需要时再用。

## 1. 日常启动

### 窗口 A · Docker 和依赖

Docker Desktop 关着时，运行 `docker desktop start --timeout 120`，或从开始菜单打开。该命令启动 Docker Desktop，最多等待 120 秒。Docker 已经打开就直接运行下面一段。 [Docker Desktop 启动命令](https://docs.docker.com/reference/cli/docker/desktop/start/)

```powershell
Set-Location -LiteralPath 'D:\java学习\直播平台'
docker --context desktop-linux compose -p livestream-dev -f infra/compose.yaml up -d --wait
docker --context desktop-linux compose -p livestream-m2 -f infra/compose.rabbitmq.yaml up -d --wait
```

- `Set-Location` 进入项目目录，让后续命令能找到 `infra` 下的配置。已经在根目录时可省略。
- 第一条 `compose` 启动 MySQL 和 SRS。MySQL 保存账号、房间和交易，SRS 接收推流并提供播放。
- 第二条 `compose` 启动 RabbitMQ。打赏收益、礼物事件和秒杀异步建单用到它。两条命令保留各自原有的 Compose 项目名称和数据卷。
- 两条命令的 `--context desktop-linux` 指定本机 Linux 容器引擎，`-p` 指定项目名，`-f` 指定配置文件，`up -d --wait` 后台启动并等待服务运行，有健康检查的容器还会等到健康。首次可能需要下载镜像。 [Compose 启动命令](https://docs.docker.com/reference/cli/docker/compose/up/)

### 窗口 B · Java 后端

另开 PowerShell，先用窗口 A 的 `Set-Location` 命令进入项目根目录。下面第一行开头的 `. ` 把已准备好的本机配置加载到当前终端。第二行用项目的 Maven Wrapper 启动后端，`-pl backend` 选模块，`spring-boot:run` 运行服务。终端保留在前台显示日志。

```powershell
. ./.local/livestream-dev.ps1
./scripts/maven.ps1 -pl backend spring-boot:run
```

### 窗口 C · Web 前端

等后端日志显示启动成功，另开 PowerShell，先进入项目根目录。下面第一行进入前端目录。第二行用项目自带的 Node 启动 Vite，只监听本机 `localhost:5173`。`ipv4first` 让前端代理优先连接本机 IPv4 后端，`--strictPort` 让 `5173` 被占用时直接提示。启动后访问 [LiveStream 本地页面](http://localhost:5173/)。

```powershell
Set-Location -LiteralPath 'web'
& ..\.local\node\node.exe --dns-result-order=ipv4first .\node_modules\vite\bin\vite.js --host localhost --port 5173 --strictPort
```

## 2. 日常关闭

在 Web 窗口按 `Ctrl+C` 停 Vite，再在后端窗口按 `Ctrl+C` 停 Java 服务。如果出现 `Terminate batch job (Y/N)?`，输入 `Y` 确认结束当前批处理。正在推流时先在 OBS 停止推流。

回到窗口 A，在项目根目录运行下方两行。第一行停 RabbitMQ，第二行停 MySQL 和 SRS。`stop -t 30` 给容器最多 30 秒完成正常退出，并保留容器及数据卷。 [Compose 停止命令](https://docs.docker.com/reference/cli/docker/compose/stop/)

```powershell
docker --context desktop-linux compose -p livestream-m2 -f infra/compose.rabbitmq.yaml stop -t 30
docker --context desktop-linux compose -p livestream-dev -f infra/compose.yaml stop -t 30
```

需要结束整个 Docker Desktop 时，运行 `docker desktop stop --timeout 120`。它请求 Docker 正常退出，最多等待 120 秒。也可以右键系统托盘的鲸鱼图标，选 **Quit Docker Desktop**。如果 Docker 还在给其他项目使用，停完上面两组容器即可。关机前等待 Docker 退出，日常避免用任务管理器强制结束。 [Docker Desktop 停止命令](https://docs.docker.com/reference/cli/docker/desktop/stop/)

### 从另一个 PowerShell 窗口停止前后端

原窗口找不到或 `Ctrl+C` 无响应时，可按进程 ID（PID）停止。`Stop-Process` 会直接结束进程，服务可能来不及做退出清理。先停 Web，再停后端，之后按上面的步骤停容器。 [Microsoft Stop-Process 文档](https://learn.microsoft.com/powershell/module/microsoft.powershell.management/stop-process)

先查谁在监听 `5173`（Web）和 `8080`（后端）。`OwningProcess` 列就是该端口的 PID。

```powershell
Get-NetTCPConnection -State Listen |
    Where-Object { $_.LocalPort -in 5173, 8080 } |
    Select-Object LocalPort, OwningProcess -Unique
```

再输入 Web 的 PID，查看进程名和完整启动命令。Web 应是本项目的 `node.exe`／Vite，后端应是本项目的 `java.exe`／Spring Boot。查不到记录或进程属于其他项目时，停止这一步。

```powershell
$liveStreamPid = [int](Read-Host '输入要核对的 PID')
Get-CimInstance Win32_Process -Filter "ProcessId = $liveStreamPid" |
    Format-List Name, ProcessId, CommandLine
```

确认是 LiveStream 的进程后，以下命令只结束该 PID。出现确认提示时输入 `Y`。停完 Web 后，对 `8080` 的 PID 重复核对和停止，再查一次监听端口确认。

```powershell
Stop-Process -Id $liveStreamPid -Confirm
```

## 3. 首次准备和按需操作

### 本机配置和依赖

[后端启动配置](.local/livestream-dev.ps1) 已写好，只保存在本机工作区的 `.local`。换电脑时可以复制这份配置并按实际端口调整。使用过自定义 MySQL 密码时，把配置里的连接参数改成该数据卷实际使用的值。默认凭据和 HTTP Cookie 配置仅用于本机开发。

| 配置项 | 作用 |
| --- | --- |
| `SERVER_ADDRESS`、`SERVER_PORT` | 把后端服务绑定在本机 `127.0.0.1:8080`。 |
| `LS_DB_URL`、`LS_DB_USER`、`LS_DB_PASSWORD` | 指定 MySQL 地址、库名和账号。默认端口为 `3306`。 |
| `LS_ORIGIN`、`LS_COOKIE_SECURE` | 匹配浏览器的 `http://localhost:5173`，允许本机 HTTP 调试登录 Cookie。 |
| `LS_MESSAGING_ENABLED`、`SPRING_RABBITMQ_*` | 启用消息投递与消费，并指定 RabbitMQ 的地址、端口 `5673` 和开发凭据。 |
| `LS_CAMPAIGN_REDIS_ENABLED` | 控制秒杀的 Redis 缓存和分布式入口限流。单实例日常启动默认关闭，库存仍由 MySQL 管理。 |
| `LS_SIM_PAYMENT_ENABLED`、`LS_PAYMENT_SECRET` | 启用本机模拟支付，在每次加载配置时生成签名密钥。 |
| `LS_SEED_*` | 首次启动时创建房主 `host` 和运营 `ops` 演示账号。已存在账号沿用原密码。退款审批可额外配置管理员。 [管理员配置](README.md) |

只在缺少 `.local/jdk-home.txt` 时执行下面两行。第一行准备本机配置目录，`Out-Null` 隐去创建目录的回显。第二行写入 JDK 25 安装路径，供 Maven Wrapper 使用。

```powershell
New-Item -ItemType Directory -Force .local | Out-Null
Set-Content -Encoding utf8 -LiteralPath '.local/jdk-home.txt' -Value 'D:\java学习\Java25'
```

`./scripts/maven.ps1 -Pweb -pl web -am verify` 启用 Web 构建配置（`-Pweb`），构建 Web 模块及所需上游模块（`-pl web -am`），并执行到验证阶段（`verify`）。它会准备 Node 和 npm 依赖。首次缺少 `.local/node/node.exe` 或 `web/node_modules` 时，在根目录运行一次。本机已有这些依赖。

### 可选检查和演示

| 什么时候用 | 命令或操作及作用 |
| --- | --- |
| Docker 启动慢或刚恢复 | `docker desktop status` 查看 Desktop 状态。`docker --context desktop-linux version` 验证 Linux 引擎，看到 `Server` 信息表示引擎能响应。 |
| 容器启动报端口冲突 | `docker --context desktop-linux ps` 列出运行中的容器和端口。默认端口为 MySQL `3306`、SRS `1935`／`8088`、RabbitMQ `5673`／`15673`。 |
| 后端启动后网页仍连不上 | `Invoke-RestMethod 'http://127.0.0.1:8080/api/v1/health/ready'` 检查后端和数据库的就绪状态，正常返回 `UP`。 |
| 礼物效果或秒杀建单没出现 | `docker --context desktop-linux compose -p livestream-m2 -f infra/compose.rabbitmq.yaml exec -T rabbitmq rabbitmq-diagnostics -q ping` 在 RabbitMQ 容器内检查它的节点是否响应。 |
| 演示直播视频 | 房主创建房间并开播后，在 OBS 填服务器 `rtmp://127.0.0.1:1935/live`，串流密钥填房间 ID，把推流发到对应直播间。 |

测试 Redis 时才需要以下操作。

1. 在窗口 A 运行 `docker --context desktop-linux compose -p livestream-redis -f infra/compose.redis.yaml up -d --wait`，启动 Redis，默认端口 `16379`。
2. 在窗口 B 加载本机配置后、启动后端前，运行 `$env:LS_CAMPAIGN_REDIS_ENABLED='true'`，启用 Redis 活动缓存和入口限流。
3. 结束测试时，在窗口 A 运行 `docker --context desktop-linux compose -p livestream-redis -f infra/compose.redis.yaml stop -t 30`，正常停 Redis。

## 4. 如果再次出现 `dockerInference` 启动报错

截图里的报错发生在 Docker Desktop 初始化 Windows 运行时套接字时。即使按正常顺序退出，这类故障仍可能复发。按以下顺序处理。 [Docker 同类故障报告](https://github.com/docker/desktop-feedback/issues/625)

1. 点击错误窗口的 **Quit**。如果托盘仍显示 Docker Desktop，就从托盘退出。保存其他 WSL 发行版里的工作后，执行 `wsl --shutdown`，再执行 `docker desktop start --timeout 120` 和 `docker --context desktop-linux version`。`wsl --shutdown` 会同时停止所有 WSL 发行版。如果同一报错仍出现，先从 Windows 开始菜单选择 **重启**，重启后再试。 [Microsoft WSL 命令](https://learn.microsoft.com/windows/wsl/reference#shutdown)
2. 仍提示 `initializing Inference manager` 和 `Docker\run\dockerInference` 时，退出 Docker 后可用 `docker desktop diagnose` 采集本地诊断。日志位于 `%LOCALAPPDATA%\Docker\log\host`。选择上传前先核对要发送的内容。 [Docker 排障文档](https://docs.docker.com/desktop/troubleshoot-and-support/troubleshoot/)
3. 本机上次同类故障通过**改名备份运行时目录**恢复。只有报错路径和目录内容符合下面的检查时才用此步骤。若目录有其他文件、命令报错或无法确认目录用途，保留现场并用诊断排查。 [本机恢复记录](LiveStream-工程问题与项目讲解.md#26-docker-desktop-启动失败阻断真实组件验收)

```powershell
# 检查 Docker 进程是否已退出，仍在运行就中止这段操作。
if (Get-Process -Name 'Docker Desktop','com.docker.backend','com.docker.service' -ErrorAction SilentlyContinue) {
    throw 'Docker 仍在运行，请先正常退出。'
}

# 根据报错指定本机运行时目录和套接字名。
$dockerRuntime = Join-Path $env:LOCALAPPDATA 'Docker\run'
$expectedSocket = 'dockerInference'
# 只有后续日志明确指向 docker-secrets-engine\engine.sock 时，才改用下列两行。
# $dockerRuntime = Join-Path $env:LOCALAPPDATA 'docker-secrets-engine'
# $expectedSocket = 'engine.sock'

# 读取并检查目标目录。目录本身必须是普通目录，里面只允许零字节的套接字类条目。
$runtime = Get-Item -LiteralPath $dockerRuntime -Force -ErrorAction Stop
if (-not $runtime.PSIsContainer -or
    ($runtime.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    throw '目标不是普通运行时目录，请停止。'
}
$entries = @(Get-ChildItem -LiteralPath $runtime.FullName -Force -ErrorAction Stop)
if ($expectedSocket -notin $entries.Name -or @($entries | Where-Object {
    $_.PSIsContainer -or $_.Length -ne 0 -or -not ($_.Attributes -band [IO.FileAttributes]::ReparsePoint)
}).Count -gt 0) {
    throw '目录内容与本机历史故障不同，请停止。'
}

# 用当前日期时间生成备份名，在原位置改名，保留目录内容。
$backupName = '{0}-stale-{1}' -f $runtime.Name, (Get-Date -Format 'yyyyMMdd-HHmmss')
Rename-Item -LiteralPath $runtime.FullName -NewName $backupName -ErrorAction Stop
```

完成改名后，从第 1 节重新启动 Docker。Docker 会重新创建运行时目录。等 `docker --context desktop-linux version` 显示 `Server` 后，再启动项目。排查期间保留改名的目录和 Docker 数据盘。**不要用错误窗口的 `Reset to factory defaults`、`Clean up data` 或 `docker compose down -v` 来处理这个端点报错。** [Docker 数据备份与恢复](https://docs.docker.com/desktop/settings-and-maintenance/backup-and-restore/)
