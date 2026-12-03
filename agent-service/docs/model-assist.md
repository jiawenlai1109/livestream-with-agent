# 可换模型的诊断辅助与降级

默认执行规则诊断。显式开启模型辅助并允许证据外发后，Worker 可调用配置好的 HTTPS Responses 或 Chat Completions 接口。两种响应经同一套证据和补查决策校验。模型重新排序当前任务的已验证证据，选择值得先排查的一项，并可从已登记候选中选一次只读补查。第二轮模型调用可用来根据补查结果重新排序。

| 阶段 | 规则和 Java 决定 | 模型能辅助 |
| --- | --- | --- |
| 基础诊断 | 任务路由、读取授权、业务证据与分类 | 接收裁剪过的订单、发布、消费、经营或节点指标 |
| 补查 | Worker 提供当前任务中的具体订单或事件，Java 再校验工具和授权 | 选择一个临时引用，或选择无需补查 |
| 报告 | 固定中文用语渲染已验证事实和排查建议，补查单独列示 | 选出应优先处理的证据，最多引用三项 |
| 补偿 | 原有 Java 预览、双人审批、执行器和业务核验 | 仅参与排查 |

模型接口接收类型、允许外发的数值和预定义状态。请求体不包含订单 ID、事件 ID、账号标识、原始业务响应、工单自由文本、Java 凭证或执行参数。模型只能引用当次请求分配的引用；Worker 将合法引用映射到本地只读工具和参数。模型输出原文不进入业务分类、审批、执行、日志或工作台。若报告中存在建议重放的原始候选，Java 仍在申请和执行时重新校验实际状态。

## 接入配置

以下变量只供 Worker 进程使用。通过秘密管理器注入凭证，可以使用进程变量或挂载只读文件。

| 配置 | 说明 |
| --- | --- |
| `AGENT_MODEL_ENABLED` | 设为 `1` 启用，默认 `0` |
| `AGENT_MODEL_EGRESS_APPROVED` | 设为 `1` 表示部署方已批准该白名单字段外发，默认 `0` |
| `AGENT_MODEL_BASE_URL` | HTTPS API 基础地址。Worker 按接口类型追加对应路径，保留供应商要求的版本前缀 |
| `AGENT_MODEL_NAME` | 供应商给出的模型标识 |
| `AGENT_MODEL_API_FORMAT` | `responses` 使用原生 Responses，`chat` 使用 Chat Completions。已有配置默认 `chat` |
| `AGENT_MODEL_API_KEY` 或 `AGENT_MODEL_API_KEY_FILE` | 两者选一。文件路径需要在 Worker 内可读 |
| `AGENT_MODEL_JSON_MODE` | 默认 `0`，以普通文本返回 JSON。服务支持 JSON 模式时可用 `1` |
| `AGENT_MODEL_TOKEN_FIELD` | Chat 接口选择 `max_tokens` 或 `max_completion_tokens`。Responses 固定用 `max_output_tokens` |
| `AGENT_MODEL_MAX_TOKENS` | 默认 512，范围 128–2048 |
| `AGENT_MODEL_TIMEOUT_SECONDS` | 整个辅助阶段的时间额度默认 8 秒，范围 1–12 秒。受当前任务剩余租约和保存余量约束 |

无需依赖厂商 SDK、会话 ID 或供应商提供的工具。Responses 使用完整响应中的助手文本，请求设为不保存，不使用服务端函数调用。GPT、DeepSeek、MiMo 公开了 Responses 接口。使用 GLM 时以选定服务实际暴露的协议为准，仍进入同一套决策校验。不同供应商的参数、模型质量和成本需用实际账号隔离验收。[OpenAI Responses](https://developers.openai.com/api/reference/resources/responses/methods/create) · [DeepSeek Responses](https://api-docs.deepseek.com/api/create-response/) · [MiMo Responses](https://mimo.mi.com/docs/zh-CN/api/chat/responses-post)对于符合接口的服务，启动参数是接入点。[OpenAI Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create) · [阿里云兼容接口](https://www.alibabacloud.com/help/en/model-studio/qwen-api-via-openai-chat-completions) · [DeepSeek Chat Completions](https://api-docs.deepseek.com/api/create-chat-completion/)

接入新供应商时，可在 Agent 服务目录运行下面的合成样本检查。最多发送四次请求，分别报告接口是否可用和模型能否选出优先问题。使用相同测试账户注入配置，命令行无需填写密钥。

```powershell
$env:PYTHONPATH = (Get-Location).Path
python tests/manual_model_assist_smoke.py
```

## 故障处理和费用边界

- JSON 无效、截断、拒答、引用超界、将常规结果置于已确认的异常之前，或临时上游故障，在总预算内最多再试一次。凭证不可用、额度不足、限流等故障直接保留基础诊断。
- 半途补查失败、查询额度不足或剩余时间不足时，显示原因并保留已取得的诊断。第二轮模型失败时，已查实的补查事实仍可展示。
- 模型端短时熔断由单个 Worker 维护。连续失败会暂停后续调用；429、无效凭证等会立即暂停，到期后恢复探测。它不是多节点共享限流。
- 每个任务授权版本最多两次模型调用，重试和换 Worker 不重置计数。只读补查每个授权版本最多一次，重启、租约接手和任务重试都不会重置。补查计入既有 Java 查询预算。复核与初次一致时结束研判，只有新证据才允许进入剩余预算内的第二轮。用户重新授权会创建新版本，需另结合供应商账户额度管理总体费用。
- 降级说明与规则报告分别保存。模型阶段完成后再次确认 Java 授权与任务状态，取消或授权变化时丢弃过时的辅助结论。

## 调度过程

管理端任务详情提供调度总数、工具种类、补查次数、工具失败及模型失败。总数从 PostgreSQL 的任务事件统计，包含历史重试和授权版本。时间线可以筛选工具、模型、失败和未完成，按任务分页读取。

- 工具步骤显示名称、诊断阶段、过滤条件类型、耗时、结果条数、证据完整性和失败状态码。输入值、业务记录原文与密钥不会出现在调度事件中。
- 模型步骤显示判断、修正或复核阶段，附证据和候选数量、耗时及错误分类。
- 未实际调用的步骤标为跳过。HTTP 请求成功但证据缺失属于证据有限。Worker 中断后没有写入结束事件的调用会标为未记录结果。

## 已验证和待验证

已用两种 Chat Completions 兼容请求模式、真实独立 PostgreSQL 和 RabbitMQ 回归。涵盖凭证错误、限流、超时、5xx、拒答、截断、跳转、配置缺失、错误引用、超出白名单、补查失败、旧 Worker 并发接手及运行中取消。用真实 Java、数据库、RabbitMQ 和浏览器完成模型接口替身联调。此前 Flash 官方 API 测试使用的是旧报告解读路径。本轮使用接口替身，未调用新配置的线上模型。

正式评估建议使用同一批历史用例和新增的正常、异常、证据不足、跨域矛盾案例，分别评分：

1. 规则分类和审批结果正确。
2. 模型能给出有证据的首要问题，排查建议可核验。
3. 模型选择补查时能够实际增加信息量，缺证据时保留不确定性。
4. 版本变更、凭证错误、限流或控制面故障时，基础诊断与授权边界依然成立。
5. 统计端到端耗时、每次任务的调用数、令牌与真实账单，评估部署的可接受成本。

密钥、生产网络隔离、数据外发授权、Java 端更细的对象查询绑定与真实模型质量仍应在部署环境验收。

