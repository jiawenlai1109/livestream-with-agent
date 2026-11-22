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
