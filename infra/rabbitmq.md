# M2 RabbitMQ 本地运行

默认 `ls.messaging.enabled=false`，只写入 Outbox，HTTP 和数据库不依赖 RabbitMQ。启用前先启动独立服务：

```powershell
docker compose -p livestream-m2 -f infra/compose.rabbitmq.yaml up -d
$env:LS_MESSAGING_ENABLED='true'
$env:SPRING_RABBITMQ_HOST='localhost'
$env:SPRING_RABBITMQ_PORT='5673'
$env:SPRING_RABBITMQ_USERNAME='livestream'
$env:SPRING_RABBITMQ_PASSWORD='livestream-dev-only'
./scripts/maven.ps1 -pl backend spring-boot:run
```

管理端口为 15673，凭据仅用于本地开发。关闭服务使用 `docker compose -p livestream-m2 -f infra/compose.rabbitmq.yaml down`，保留数据卷。RabbitMQ 恢复后 relay 自动重试；`outbox_events` 的 `attempts`、`last_error`、`next_attempt_at` 用于排查。消费者持续失败五次会进入 `livestream.m2.failed` 死信队列，同时 `outbox_consumer_failures` 保存错误与次数。修复原因后，运营通过 P40 重放接口将原 Outbox 事件重新入队。`afterCommit` 允许重复，必须保持幂等。消费事务由 inbox 的 `event_id` 去重。 [M4 操作及状态](../contracts/m4.md)

复现「数据库已提交，ACK 前通道中断」时，设置下面的测试变量。测试使用随机路由和独立临时队列，主动关闭未确认通道，验证 RabbitMQ 重投与消费者去重。

```powershell
$env:LS_TEST_RABBIT_PORT='5673'
$env:LS_TEST_RABBIT_USER='livestream'
$env:LS_TEST_RABBIT_PASSWORD='livestream-dev-only'
./scripts/maven.ps1 -pl backend -am test '-Dtest=OutboxBoundaryTest'
```
