# LiveStream 管理端 Agent · C-AG0 框架验证与选型结论

> **日期：** 2026-12-01 · **状态：** C-AG0 隔离技术验证已完成，20/20 项通过  
> **前置：** [项目基线与 Java 能力确认](LiveStream-Agent项目基线与Java能力确认.md) 已完成。  
> **结论建议：** 第一阶段优先考虑轻量自研、有限状态编排 + 独立 Agent MySQL 存储 + REST API + RabbitMQ；LangGraph + PostgreSQL 验证通过，作为复杂工作流的明确备选。该建议是本轮技术评估，框架最终选定与 C-AG1 尚待项目主责确认；不覆盖之前的 ADR 评审稿。
> **后续决定（2026-12-01）：** 用户已明确选择原 LangGraph + 独立 PostgreSQL + REST API 方案；下文建议和原始实验数据保留为历史证据。最新契约及实现证据见 [C-AG1 与 P10–P21 交付](LiveStream-Agent-C-AG1及P10-P21交付与联调记录.md)。

## 1. 验证目标和方法

用相同单域分析、跨域订单/消息诊断、人工审批和权益事件复查场景，比较以下三种组合：

1. LangGraph StateGraph + PostgreSQL，上游 PostgresSaver。
2. 轻量自研有限状态机 + PostgreSQL，用于同存储条件的执行逻辑对照。
3. 轻量自研有限状态机 + MySQL，用于检验现有项目是否可在不新增 PostgreSQL 技术栈的情况下支持第一阶段。

全部使用独立真实 PostgreSQL（16.16）、MySQL（8.4.13）、RabbitMQ（4.2.9）容器、合成固定模型/数据及本地假 Java REST 服务。假 Java 是 Python 测试替身，不是现有后端；业务效果只是测试计数。每次流程推进由新 Python 子进程执行；强退时不执行正常 finally，之后使用同一持久 task/thread/action ID 恢复。没有连接原业务库、原消息队列或模型厂商。

锁定版本：Python 3.12.7、LangGraph 1.2.24、langgraph-checkpoint 4.3.2、Postgres saver 3.2.1、psycopg 3.3.9、PyMySQL 1.2.4、Pika 1.5.0、Pydantic 2.14.4。`pip check` 无破损依赖；[版本锁](experiments/agent-c-ag0/requirements.lock.txt)、[依赖元数据](experiments/agent-c-ag0/dependency-metadata.json)、[源码指纹](experiments/agent-c-ag0/source-manifest.json) 保存了证据。未做独立 CVE 扫描或生产许可证审查。

## 2. C0 验收结果

| 编号 | 实验 / 可核查结果 | LangGraph + PG | 自研 + PG | 自研 + MySQL |
| --- | --- | :-: | :-: | :-: |
| C0-01 | 单域 trace 仅 Router → AG-BIZ；跨域实际取得 ORDER/MQ 并汇聚证据，各一次读取。 | PASS | PASS | PASS |
| C0-02 | 注入 MQ 503，已成功 ORDER 不重查；MQ 读取 2 次；候选发送前、假 REST 接受后、审批中断后强退（71/72/73），2 次候选请求只登记 1 个，恢复 WAIT_APPROVAL。 | PASS | PASS | PASS |
| C0-03a | 未批准/错误角色拒绝；提前/重复唤醒、重复批准；假 Java 接受后丢响应、执行器强退（74），重新取得同 actionId 回执；执行请求 1 次、模拟效果 1 次、复查权益 1 份。 | PASS | PASS | PASS |
| C0-03b | 拒绝、模拟过期、模拟失效状态均给 PARTIAL，未调度执行，效果 0。 | PASS | PASS | PASS |
| C0-04a | 两独立 worker 争用同一任务，第二个 BUSY；持锁进程强退后新 worker 续行，epoch 1→2，旧 epoch 写入被拒。 | PASS | PASS | PASS |
| C0-05 | 结构化输入，拒绝 6 类非法计划/动作，包括任意路由、假批准、超域预算、第二次追加计划；实际外部模型调用及费用 0。 | PASS | PASS | PASS |
| C0-04b（共享） | 真实 RabbitMQ 首次取消息、持久 Inbox+Job 同事务提交后关闭连接且未 ACK；再次投递 redelivered=true，唯一逻辑任务 1，同 ID 异内容拒绝。 | PG 共享 PASS | PG 共享 PASS | MySQL PASS |

最终原始结果：[PostgreSQL 双候选（13/13）](experiments/agent-c-ag0/results-postgres.json)，[MySQL 自研候选（7/7）](experiments/agent-c-ag0/results-mysql.json)。共 20 个用例记录，无失败；不是 20 个完整业务功能验收。

### 2.1 恢复与审批边界

LangGraph 的检查点自动保留了失败 superstep 的成功分支；自研方案需要显式保存每个已取得的分支结果并在恢复时补跑缺失分支。两者都必须独立使用持久候选 ID、应用作业、同 thread 独占、旧 worker fencing、Java 权威决定回查及动作幂等：框架本身不能保证外部写操作只生效一次。

在三种组合里，测试都以不同进程模拟审批等待、丢失回执和 worker 强退。真实消息重投分别在两种数据库上验证了持久入箱事务；测试未使用直播平台原业务 exchange、队列或 MySQL。

## 3. 资源和选型对比

每种候选有 17 个正常返回的非 executor worker 样本，混合启动、恢复、BUSY、唤醒等步骤。表中耗时是子进程已启动后测的 worker 步骤耗时，包含该候选运行期导入/持久读取等；CPU 和内存为单进程观测，**不是业务吞吐、在线延迟或容器全量资源基准**。实际模型推理和 Java 业务操作均未计入。

| 候选 | 样本中位耗时 | 最大观测 RSS | CPU 时间中位值（每进程） | 需要维护的机制 |
| --- | ---: | ---: | ---: | --- |
| LangGraph + PG | 1,008.93 ms | 84.07 MiB | 1.516 s | 现成图/检查点和 interrupt；应用仍需调度、审批、鉴权及幂等。 |
| 自研 + PG | 43.24 ms | 50.16 MiB | 0.578 s | 自己保存分支、节点、恢复、审批等待；增加 PG。 |
| 自研 + MySQL | 39.62 ms | 51.32 MiB | 0.719 s | 同一有限状态机与 MySQL 存储，使用 session lock 和 epoch。 |

这些结果仅说明此次小型固定流程三者均可行，且本次自研执行路径的进程开销较小；长驻 worker 中 LangGraph 的导入开销会摊薄，不能据此声称自研在生产中快多少倍。数据与 CPU 工作样本可从原 JSON 的 `workerObservations` 复核。

### 3.1 本阶段建议：有限自研，而非通用框架重造

第一阶段只有四个专业 Agent、固定混合路线与一项审批后执行，实测自研 MySQL 已覆盖当前最重要的恢复边界。考虑 LiveStream 已有 MySQL/RabbitMQ、同机资源压力，以及引入额外数据库的维护成本，建议本阶段选择轻量自研 Runtime + Router/Orchestrator + 显式任务状态机。Python 只连接独立 Agent MySQL 数据库或受限独立 schema（独立账号/迁移/备份，是否共实例要再验证资源隔离），不得连接 Java 业务表；Java 仍通过 REST 提供数据与权威审批。

这不是对 LangGraph 的否定。若未来出现多个动态分支、动态子图、复杂暂停恢复、图版本长期迁移或重做通用工作流引擎的需求，应优先复评已经跑通的 LangGraph；保持统一 Task/Tool/Agent 合约和可替换引擎接口。实际实现时自研方必须为每种节点恢复、异常边、预算、租约、版本兼容编写明确测试，不能把 PoC 当完整生产引擎。

## 4. 尚未验证与下一关口

- 本轮不是四 Agent 完整实现：只跑 AG-BIZ 单域、AG-ORDER/AG-MQ 跨域及固定合成动作；AG-SYS 与真实数据工具在 C-AG1/后续工作包。
- 模型、预算和候选验证为固定合成示例及输入边界；未验证真实 LLM 准确率、付费预算、生产级跨节点租约/图迁移、实际审批 TTL 或人员认证；过期/失效为测试替身注入的权威状态。
- 没有调用真实 Java 重放或验证其新动作网关与现有 MySQL 的事务参与；实际权限、幂等和相关业务不变量必须在 AG-P40 使用真组件验收。假 Java 审批记录在测试父进程内，验证的是 Python worker 恢复，不是 Java 服务崩溃。
- 两条数据库路线均未进行长期压力/容量、数据库灾难恢复或安全审查；Pika 1.5.0 测试使用的 BlockingConnection API 已给出弃用警告，生产 RabbitMQ 客户端要在 C-AG1 再评估。
- [复现说明](experiments/agent-c-ag0/README.md) 包含核心实测方法及便捷脚本。该脚本做过语法检查，验收用例实际通过独立 Docker 命令与 Python runner 执行。

**C-AG0 已结束。** 不进入 C-AG1、不开发正式 Runtime、四个 Agent 或 Java 核心业务。下一关口由项目主责确认框架和存储取舍，并按现有 DAG 冻结 REST、消息、工具与权限契约。
