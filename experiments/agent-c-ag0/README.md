# C-AG0 隔离技术验证

不是正式 Agent 服务。所有订单、角色、审批、事件和业务效果都是本地合成数据。`mock_java.py` 是 Python 实现的假 Java REST 服务，不是现有 Java 应用。三个测试容器只通过随机本机回环端口提供服务；数据库名固定 `cag0_only`，不连接直播平台原数据库、队列或外部模型。

## 文件

- `mock_java.py`：受控 REST 测试替身，包含模拟人类审批、唯一候选/回执及响应丢失。
- `poc.py`：LangGraph + PostgreSQL 与固定有状态轻量编排两种执行引擎，子进程可强制退出并恢复；共享隔离执行器和 PostgreSQL 持久接口。
- `mysql_store.py`：自研路线的 MySQL 持久适配。
- `run_suite.py`：相同合成用例、真实 PostgreSQL/MySQL/RabbitMQ、小型假模型与故障注入，输出 JSON。
- `requirements.lock.txt`：本次实际锁定的 Python 环境；`dependency-metadata.json` 为包元数据。
- `results-postgres.json`、`results-mysql.json`：最终两轮测试结果。
- `baseline-manifest.json`、`java-test-summary.json`：原 Java 基线与测试记录。
- `source-manifest.json`：本次 Python 测试源和锁定文件的 SHA-256；未提交 Git 时的代码版本证据。
- `docker-evidence.txt`：测试容器镜像、版本及关闭记录。

## 复现

要求本地 Python 3.12 与运行中的 Docker Desktop。只使用本实验容器和合成数据。

```powershell
pwsh -NoProfile -File experiments/agent-c-ag0/run_lab.ps1 -InstallDependencies
```

以后复用已安装的局部依赖可省略 `-InstallDependencies`。自动脚本只负责启动和关闭本次自身创建的三个容器，结果写入 `.local/agent-c-ag0/replay-<ID>/`，不覆盖历史证据；此包装脚本做过 PowerShell 语法检查，最终验收实际使用的是如下相同核心 Python 命令（容器随机端口由实际启动结果提供）：

```powershell
$env:PYTHONUTF8='1'
$env:PYTHONDONTWRITEBYTECODE='1'
$env:LANGSMITH_TRACING='false'
$env:LANGCHAIN_TRACING_V2='false'
# 指定本轮独立容器的 CAG0_PG_DSN / CAG0_MYSQL_PORT / CAG0_MQ_PORT
$env:CAG0_BACKEND='mysql'
& .local/agent-c-ag0/venv/Scripts/python.exe -B experiments/agent-c-ag0/run_suite.py --engines self --output .local/agent-c-ag0/mysql-replay.json
$env:CAG0_BACKEND='postgres'
& .local/agent-c-ag0/venv/Scripts/python.exe -B experiments/agent-c-ag0/run_suite.py --output .local/agent-c-ag0/postgres-replay.json
```

实际环境：Python 3.12.7、PostgreSQL 16.16、MySQL 8.4.13、RabbitMQ 4.2.9。前者 13 项通过，后者 7 项通过。更换版本应重新验证，不能把本地假服务成果当作真实业务审批或生产容量验收。禁止用真实业务账号、数据或模型凭据运行本实验。
