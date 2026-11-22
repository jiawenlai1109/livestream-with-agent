# LiveStream 开发计划与分工

本计划供首版 Web 并行开发使用，需求基线为 [v1.02](LiveStream-需求规格说明书.md)。后端采用 JDK 25、Spring Boot 4.1.x 和 Maven Wrapper。Web 采用 Vue 3、TypeScript 和 Vite。按业务域分工，在同一个 Spring Boot 应用内集成。

## 1. 工程结构与依赖隔离

| 位置 | 用途 |
| --- | --- |
| 根目录 `pom.xml`、`mvnw.cmd`、`mvnw`、`.mvn/` | Maven 聚合构建。固定 Wrapper、Spring Boot 和构建插件版本。默认构建 `backend`，启用 `web` profile 时加入前端构建。 |
| `backend/` | 一个可运行的 Spring Boot Maven 模块。按账号、直播、互动、钱包、礼物、支付、订单、优惠券、秒杀和运营分包。模块间通过公开服务接口或事件协作。 |
| `web/` | Vue 应用和 npm 锁文件。Maven 的 `web` profile 通过 `frontend-maven-plugin` 安装项目内的 Node/npm，执行 `npm ci`、类型检查和构建。[插件文档](https://github.com/eirslett/frontend-maven-plugin) |
| `contracts/` | 各业务域的 OpenAPI、WebSocket 消息、异步事件和示例数据。由接口提供方维护，消费方审阅。 |
| `infra/` | 按阶段启用的 Docker Compose 配置。MySQL、SRS、Redis、RabbitMQ 按工作目录或 CI 作业设置 Compose 项目名，分离网络和数据卷。并行启动时为各环境分配独立宿主机端口。[Compose 项目名](https://docs.docker.com/compose/how-tos/project-name/) |

**项目构建入口。** P00 建立 `scripts/maven.ps1`。脚本读取当前项目的 JDK 25 路径配置，检查 JDK 版本，并在子进程中设置 `JAVA_HOME`。父 POM 设置 `maven.compiler.release=25`，通过 Maven Enforcer 约束 Maven 运行时为 JDK 25。当前终端解析到 Java 8，构建入口应直接验证用户选定的 JDK 25。[Spring Boot 4.1 系统要求](https://docs.spring.io/spring-boot/4.1/system-requirements.html) · [Maven Enforcer](https://maven.apache.org/enforcer/enforcer-rules/requireJavaVersion.html)

**本地目录。** 构建入口把 `MAVEN_USER_HOME` 指向工作区的 `.local/maven`，将 `-Dmaven.repo.local` 指向 `.local/maven/repository`，两者均使用解析后的绝对路径。前者隔离 Maven 发行包，后者隔离 Maven 依赖和插件。Node/npm 安装目录为 `.local/node`，npm 下载缓存为 `.local/npm-cache`，前端依赖落在 `web/node_modules`。本地 JDK 路径、缓存及构建产物加入 Git 忽略。Docker 服务通过 Compose 管理运行环境，Java SDK 在对应工作包启动时由 Maven 引入。[Maven Wrapper](https://maven.apache.org/tools/wrapper/) · [Maven 配置](https://maven.apache.org/guides/mini/guide-configuring-maven.html)

| 构建目的 | P00 交付的命令 |
| --- | --- |
| 检查项目实际使用的 Maven 与 JDK | `./scripts/maven.ps1 -v` |
| 快速验证后端 | `./scripts/maven.ps1 -pl backend -am verify` |
| 构建前后端并检查前端类型 | `./scripts/maven.ps1 -Pweb verify` |
| 运行已接入的数据库及消息组件集成用例 | `./scripts/maven.ps1 -Pintegration verify` |

## 2. 责任分工

角色是维护边界，同一个人可以负责多个角色。每个工作包有一位主责，涉及共享接口、数据迁移和账务不变量时，由相邻责任人审阅。

| 主责 | 负责交付 | 主要交接对象 |
| --- | --- | --- |
| A 工程与账号 | 父 POM、构建与 CI、账号、会话、角色权限、Compose 和 Flyway 迁移集成 | 向各方提供构建命令、登录态和测试账号，协调跨模块依赖。 |
| B Web | 直播间、钱包、活动及运营页面，播放器、WebSocket 客户端和页面状态 | 使用契约示例与 mock 开发，向 F 提供关键操作的浏览器验收路径。 |
| C 直播与互动 | 开播关播、房间和直播会话、SRS 接入、弹幕、禁言和在线状态 | 向 B 提供播放地址和实时协议，消费 D 发布的礼物事件。 |
| D 钱包与交易 | 账本、礼物扣款、模拟支付、充值和秒杀订单、退款、主播虚拟收益 | 向 B 提供订单状态与账务查询，和 E 约定锁券、核销、库存预占与支付确认。 |
| E 优惠券与秒杀 | 注册八折卡、每日五折卡批次和额度、优惠券状态、秒杀配置、限购和库存预占 | 消费 A 的注册完成信号。向 D 提供试算、权益预占和结算操作。 |
| F 集成与可靠性 | Outbox 投递与去重基础设施、故障验收、运营异常处理、对账和压测报告 | 按现行需求的 AC 编号验证链路。D、E 保留各自的交易写入和对账口径。 |

两人并行时，建议一人承担 A、D 和 F 的集成协调，另一人承担 B、C。E 按当前里程碑单独开工作包交给当轮有余力的人。可投入第三人时，优先把 E 独立交给第三人，解除优惠券与秒杀对交易开发的排队。

## 3. 工作包与合并顺序

| 工作包 | 主责 | 开工条件与可并行项 | 完成条件 |
| --- | --- | --- | --- |
| P00 工程底座 | A | 可立即开工。P01 契约草拟可同时开始。 | 项目内 Maven/JDK 25 构建，MySQL 和 SRS 的本地启动配置，前后端各一个编译入口。初始化 Git 后提交可构建的基线。 |
| P01 M1 契约与样例 | A、B、C，A 主责 | 可立即草拟账号、房间和 WebSocket 契约。 | 登录、进房、播放、弹幕和拒绝场景均有请求与响应示例，B 可以启动 mock 页面。 |
| P10 登录与直播间 | A、C，C 主责 | P00、P01 就绪。与 P11 并行。 | 登录鉴权、测试流播放、直播会话与弹幕闭环，覆盖切房、基本禁言和重连。 |
| P11 Web 直播页面 | B | P01 就绪即可使用样例开发。与 P10 交叉联调。 | 两个浏览器会话通过 AC-01。 |
| P20 钱包打赏与模拟支付 | D | 交易契约就绪后开工。与 P21、P22、P23 并行。 | 扣款、流水和 Outbox 同事务，模拟通知只入账一次。通过 AC-02、AC-04。 |
| P21 充值优惠与发券 | E | 与 A、D 确认注册事件、优惠券状态和试算输入输出后开工。 | 按活动和北京时间日期唯一生成日批次。注册发券、当日漏跑补偿、跨节点重复触发和每日额度验证通过。充值折扣计算与核销在业务口径确认后联调。 |
| P22 Outbox 与 RabbitMQ | F | 有示例事件即可开始。与 P20 并行。按需通过项目内 Maven 引入 `spring-boot-starter-amqp`，通过 Compose 启动 RabbitMQ。 | 验证发布确认、不可路由消息处理、消费去重和持久化后的消费确认。RabbitMQ 中断后恢复投递，通过 AC-03。[Spring Boot AMQP](https://docs.spring.io/spring-boot/4.1/reference/messaging/amqp.html) · [RabbitMQ 确认机制](https://www.rabbitmq.com/docs/confirms) |
| P23 Web 钱包与打赏 | B | 钱包、券和礼物契约就绪后用 mock 开发。 | 展示充值、券状态、余额和礼物结果，和 P20、P21 联调。 |
| P30 秒杀预占与活动 | E | 订单状态和事件契约就绪后开工。与 P31、P32 并行。 | 活动配置、限购、预占、库存回收、数字权益和并发用例。 |
| P31 异步订单与关单 | D | 使用 P30 的预占事件样例开工，复用 P20 支付和 P22 投递。 | 唯一建单、支付与关单竞争、迟到支付退款，通过 AC-05～07。 |
| P32 Web 秒杀与运营页面 | B | 秒杀与运营接口有样例后可按页面分别开发。 | 展示排队、售罄、待支付、超时和结果查询，接入运营授权后的管理操作。 |
| P40 补偿与运营 | F | 可在 P20 后提前编写故障用例。最终联调依赖 P31。 | 补偿、死信重放、对账、审计和权限验收，通过 AC-08～09。 |
| P50 多实例与压测 | F | P10 完成后可先测连接和扇出。全链路依赖 P40。 | 运行 AC-10，提交延迟、吞吐、广播扇出、积压及账务和库存对账结果。 |

**里程碑合并顺序。** 先合入 P00 与 P01，再合入可独立验证的 M1 后端与 Web。M2 先合入账本、优惠券和投递基础能力，再合入充值用券、礼物展示和 M2 Web 联调。M3 先合入预占与订单状态，再合入关单和权益发放。M4、M5 汇总故障与容量验证。各阶段的 mock 页面和测试可提前开发，按相应契约验收后接入真实服务。

## 4. 异步交接与发布验收

| 交接 | 约定 |
| --- | --- |
| A、C → B | 交付登录、房间与会话 ID、播放地址、WebSocket 订阅和错误示例。约定断线后重新拉取房间快照。 |
| A → E | 交付注册完成事件或公开服务接口，携带稳定账号 ID。E 验证同一账号重复触发只获得一次注册八折卡。 |
| E ↔ D | E 提供优惠试算、券和库存的预占、核销与释放。D 保存订单价格、到账币数和券引用，负责支付状态裁决。相关的订单状态与券或库存状态在同一事务内修改。秒杀预占通知携带唯一预占 ID，D 按该 ID 幂等建单。 |
| D、E、C ↔ F | 在对应业务提交中写 Outbox。约定事件 ID、业务 ID、事件版本和消费幂等键。F 提供重复投递、停 MQ 和重启消费者的验收用例。 |
| 各业务 → B、F | HTTP 契约列出权限、错误码、金额单位、幂等键与状态值。至少提供成功、拒绝和可重试样例。 |

每个任务分支对应一个工作包或可独立验证的子任务。多个分支同时开发时，各自使用独立的 Git 工作树或检出目录。先合入兼容的契约和示例，再合入实现。调用方可继续使用同一份 mock，直到端到端联调。每次交接附上工作包编号、变更接口、迁移及启动方式、验证命令和通过的 AC 编号。涉及父 POM、公共迁移目录或共享状态机的改动由对应责任人统一合入。Flyway 迁移编号在合并前由 A 核对，已合入的迁移需要调整时追加新的迁移。

**优惠券联调条件。** 每天北京时间 00:00 开放领取 100 张五折券，每人每天限领一张，当天有效，每笔充值限用一张券。五折券最高减免 50 元，按原价和 1:10 汇率发币。新注册发八折卡。P21 实现批次、领取和核销，P20 按订单金额快照入账。八折卡细则、跨日支付及关单释放仍待确认。接口和样例见 [M2 契约](contracts/m2.md)。

**合并检查。** 单个工作包通过对应的 Maven 或 Web 验证。里程碑联调使用真实 MySQL 和模拟支付，覆盖同笔充值重复通知、并发库存竞争、过期释放和账务对账。优惠券补充验证重复注册事件、零点重复执行、每日额度及关单后的券状态。M5 再验证暂定性能目标。各工作包的测试数据、操作与预期结果见[首版测试用例](LiveStream-首版测试用例.md)。
