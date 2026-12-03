# LiveStream Agent service

Phase I read-only foundation: Python 3.12, LangGraph, FastAPI, independent PostgreSQL, RabbitMQ control events and a bounded Java REST client. BIZ, ORDER, SYS and MQ are available, including explicit two/three-domain plans and an admin workbench. The default worker runs without an external model. Business actions are disabled by default.

- [P10 runtime / startup / tests](docs/P10.md)
- [P11 Java configuration / event relay](docs/P11.md)
- [P20 business analysis](docs/P20.md)
- [P21 order diagnostics](docs/P21.md)
- [P22 system diagnostics](docs/P22.md)
- [P23 MQ and compensation diagnostics](docs/P23.md)
- [P30 hybrid orchestrator and workbench](docs/P30.md)
- [v1 contracts](../contracts/agent-v1/README.md)
- [Integration handoff](../LiveStream-Agent-C-AG1及P10-P21交付与联调记录.md)
- [Four-domain G2 core integration handoff](../LiveStream-Agent-P22-P30交付与G2验收记录.md)

Install `requirements.lock.txt` in an isolated Python environment. Local component and full integration test commands are in the individual handoffs. The opt-in `tests/manual_e2e.py` starts actual Java/Python processes using only disposable test services supplied through environment variables; it refuses to run without an explicit disposable-database acknowledgement. Never point it at existing business data.

## 后续阶段证据

- [G3 隔离审批与执行证据](docs/g3-verification.json)
- [P50 运行与恢复交接](docs/P50.md)
- [G4 逐项验收矩阵](docs/G4.md)
- [DeepSeek Flash 隔离验收](docs/DeepSeek-Flash.md)
- [可换模型的诊断辅助与降级](docs/model-assist.md)
- [订单诊断会话](docs/order-conversations.md)
