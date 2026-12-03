# LiveStream Agent · C-AG1 与 P10/P11/P20/P21 交付记录

**日期：2026-12-01。** 用户确认原方案：Python 3.12 + LangGraph + 独立 PostgreSQL + Java Spring Boot REST + RabbitMQ。第一阶段仍为四个专业 Agent、混合组织、业务影响动作经独立人类审批。本批交付只读底座与前两个专业域；G2、G3 尚未完成，业务写入口保持不可用。

## 1. 交付与验证状态

| 工作包 | 本批实现 | 实际验收 / 状态 |
| --- | --- | --- |
| C-AG1 | OpenAPI 3.1、事件 JSON Schema 2020-12、任务/报告/工具 DTO、角色/权限边界、指标时间与单位、fixtures、校验脚本 | 标准验证通过：18 个 REST 操作、14 个 HTTP 示例、8 类合法事件、5 类非法事件、4 种工具过滤器、1 个报告样例；真实 E2E 报告及运行轨迹再次校验通过。后续域/审批接口保留，未实现功能不得视为已验收 |
| AG-P10 | FastAPI 内部 API、LangGraph、独立 PG 任务/作业/入箱、lease/fence、恢复、固定 REST 客户端、可注入假模型、单域 Router、任务轨迹、独立 Compose | Python 合并测试共 20 项通过、0 跳过：其中 Runtime/API/路由/PG/Rabbit 10 项；含真实 PG/Rabbit 重投、检查点复用和过期 lease。真实 Java E2E 另见下文 |
| AG-P11 | Java 管理端入口、所有者与域/当前角色/grant 校验、注册式只读工具、V12 控制迁移、独立 Rabbit 控制 Outbox、Runtime 状态代理、默认关闭的有界 DEAD 采样 | 3 个 H2 测试 + 1 个真实 MySQL/RabbitMQ 集成测试通过；真实事务回滚、单次同时重复受理、确认/mandatory return、去重及授权过期/轮换。认领尚未实现；采样仅使用预配置 MQ 任务 |
| AG-P20 | Java 经营聚合、事件时点、币/分、缺失标记、UTC 日趋势和主播前十；Python 生成结构化报告 | 3 个 Python 测试、2 个 Java 测试（H2 + 真实 MySQL）通过；真实事件去重、跨期退款、缺失源事件等 |
| AG-P21 | 礼物/充值/秒杀单号、批量及有界异常扫描、账本/支付/预占/权益/事件关联、确定性诊断与完整性保护 | 7 个 Python 测试、2 个 Java 测试（H2 + 真实 MySQL）通过；使用 V1–V12 真实迁移，含证据截断、宽限、退款与隐私字段屏蔽 |

四个开发子 Agent 使用用户指定 `gpt-6.1-terra`、medium 档位。由于主会话占一个并发槽，先运行 P10/P11/P20，P20 首轮完成后启动 P21，并复用原子 Agent 补做实测修正；未创建额外的业务 Agent，所有代码与测试由主会话统一核对。

## 2. 真实端到端验证（G1 核心只读链路）

环境：独立临时 PostgreSQL 16 / MySQL 8.4 / RabbitMQ 4.2，Java 实际 Spring Boot JAR、Python FastAPI、真实 consumer 及 LangGraph worker；独立 MySQL/PG 数据库，服务绑定回环，全部合成数据。Flyway 实际执行 V1–V12。测试入口 [manual_e2e.py](agent-service/tests/manual_e2e.py)，启动参数仅使用测试库与临时凭据，不调用外部模型或真实业务。

```mermaid
flowchart LR
    A[运营 Cookie / REST 202] --> B[Java Task + Control Outbox / MySQL]
    B --> C[独立 RabbitMQ Agent topic]
    C --> D[Python Inbox + Job / PostgreSQL]
    D --> E[Router + LangGraph]
    E --> F[AG-BIZ 或 AG-ORDER]
    F -->|受限只读 REST| B
    E --> G[PG 报告与事件轨迹]
    G --> H[FastAPI 内部查询]
    H --> I[Java 所有者校验后返回报告]
```

| 用例 | 预期 / 实际 | 状态 |
| --- | --- | --- |
| 指定 BIZ | Router → BIZ，经营报告及轨迹 | SUCCEEDED |
| 指定 ORDER | Router → ORDER，合成不存在订单给 UNKNOWN 证据；报告生成成功不代表订单正常 | SUCCEEDED |
| AUTO + 明确时间窗 | Router → BIZ，单域证据 | SUCCEEDED |
| AUTO + 无结构化条件 | Router 无确定候选，不调领域工具，进入人工补充 | WAITING_INPUT |

每个任务验证受理与相同 requestId 返回同 ID、变更请求 409；实际 HTTP 验证无服务身份 401，显式领域跨域工具 403，HOST 不可访问管理端 403，P40 预留执行 404。没有真正执行动作接口。结果和事件在主会话再次按标准契约校验。

首次 E2E 在最后检查发现旧全局异常处理使未映射动作接口返回 500；在新增 Agent 控制器明确保留路径返回 404，重新构建并通过全链路。没有修改旧业务异常处理器。最终原始证据位于 `.local/agent-p10-p21/e2e-4c39996a/result.json`（本机 ignored），源代码可复现。开发用 Compose YAML 已解析；Compose 整体未实际构建启动，本次采用外部临时容器与本地进程。

## 3. 回归、工程保障和基线保护

- Java 全量常规回归：`scripts/maven.ps1 -o -pl backend -am test package`，**52 项总计，44 通过、8 项条件测试跳过、失败/错误 0，BUILD SUCCESS**。8 个跳过包含原 5 个实服务条件测试及 Agent 的 3 个 opt-in 实服务测试；后者已在隔离环境分别成功执行。原 M1–M4 容量验收等未因此改变。
- Python：`python -m unittest discover -s agent-service/tests -v` 配置隔离 PG/Rabbit 环境后 20 项通过、0 跳过；`pip check` 无破损依赖。合并测试包含 P20/P21 的 10 项，不重复合计。
- C-AG1：`PYTHONPATH=.local/contract-review` 下 `python contracts/agent-v1/validate.py` 标准验证通过。
- Git HEAD 仍为 `80dc0e353b4250ce79ae5e1ff7cee250e5d132c5`，C-AG0 基线清单的 146 个原文件逐个 SHA256 验证未变化；本批新增代码、契约和文档留在工作目录，未提交、未暂存。原本已有的未提交业务改动未被覆盖。V12 是新增唯一迁移，不改 V1–V11。
- 三个本轮临时容器按 label 和完整 ID 核对后停止并自动删除；停机前确认未运行其他容器，随后 Docker Desktop 恢复初始停止状态，Java 测试进程已退出。可独立保留的机器可读摘要：[verification.json](agent-service/docs/verification.json)（真实 E2E 原结果 SHA256、运行轨迹与测试数量）。

## 4. 仍需后续关口验证的边界

- P10 只有直接路由和确定性假模型；无真实 LLM、跨域 Orchestrator、全局/全任务持久预算、进程级 CPU 强制超时、长期多 worker/DR/图迁移验证。人工等待已能呈现，但 AUTO 人类补充结构化参数后续作协调仍待完整实现。P10 实现本身未做 OS 强杀；C-AG0 独立 PoC 做过，不能混为一谈。
- P11 人类认领尚未实现；自动异常通知仅对配置的授权 MQ 任务采样近 7 日 DEAD 原事件，不新建系统案件、不做完整 episode 开关/再恶化触发。Java 控制状态与 Runtime 状态分别返回，取消与完成竞争及复杂人类输入要在后续工作中统一。真实生产身份签发、权限范围细化及最小 Broker ACL 尚未验收。
- P20 UTC 日统计未实现北京时间自然日、房间贡献排行和同比/环比。长期真实数据性能、时间区一致性及跨语句并发快照仍需实测。原始事件保留策略可能导致付费聚合全局缺失，必须显式治理。
- P21 窗口异常扫描覆盖已定义候选条件，不是全量异常普查；每次候选最多 20、无游标，关联证据最多 100，需缩短窗口；未验证真实支付渠道、真实业务消息重放或运行中的库存/权益并发不变量。
- P22/P23/P30：系统故障、MQ/补偿、复杂 Orchestrator、管理台 UI 尚未开始；G2 四个 Agent 只读完整验收未完成。P40/G3 人工审批权威网关及动作执行尚未开发，默认拒绝所有写操作；P50/G4 与原独立压测机 AC-10 后续独立验证。

详细面试/工程问题见[Agent 工程问题与面试复盘](LiveStream-Agent工程问题与面试复盘.md)，各工作包详情见 [P10](agent-service/docs/P10.md) · [P11](agent-service/docs/P11.md) · [P20](agent-service/docs/P20.md) · [P21](agent-service/docs/P21.md)。
