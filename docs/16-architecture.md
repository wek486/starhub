# 星集 StarHub 架构说明（V0.15）

这份文档讲清楚四件事：系统由哪些部分组成、数据归谁管、一次请求怎样流过系统、出了故障靠什么恢复。表结构与状态机细节见 [技术设计](02-design.md)，端口与环境变量见 [开发与运维手册](00-dev-guide.md)。

## 1. 组成

```mermaid
flowchart LR
  subgraph Clients[客户端]
    W[网页端 Vue 3]
    M[小程序 / H5 uni-app]
    D[Windows 桌面 Tauri 2 + Rust]
    A[管理后台 RuoYi-Vue3]
  end
  W & M & D -->|HTTPS / WebSocket| G[Gateway :8080]
  A --> R[RuoYi 后端 :8200]
  R -->|内部密钥| C
  G -->|/api/v1/**| C[Core :8100]
  G -->|/api/v1/marketing/**| MK[Marketing :8130]
  G -->|/api/v1/im/** · /conversations/**| IM[IM ×2 :8140/8141]
  G -->|/api/v1/search/**| C
  C -->|Feign| S[Search :8120]
  IM -->|Feign /internal/im/**| C
  MK -->|Feign /api/v1/me| C
  C -- outbox --> MQ[(RabbitMQ)]
  MQ --> S --> ES[(Elasticsearch)]
  MK -- Redis Stream → relay --> MQ --> MK
  C & MK & IM --> DB[(MySQL)]
  G & C & MK & IM --> RD[(Redis)]
  C --> OSS[(OSS 私有桶)]
  N[Nacos] -.注册 / 配置.-> G & C & MK & IM & S
```

| 组件 | 负责 | 不负责 |
|---|---|---|
| Gateway | 唯一入口；发放请求号；令牌桶限流（用户 / IP / 活动）；剥离客户端伪造的内部头；`/internal/**` 一律不路由 | 业务判断 |
| Core | 账号与会话、商品与审核、订单、跑腿、社区与活动、商家、扫码登录、通知中心、图片 | 抢券、聊天消息 |
| Marketing | 限量活动、Lua 预占、可靠转发、异步发券、核销、对账与补偿 | 用户身份（调用 Core 的 `/api/v1/me` 校验） |
| IM | 会话与消息落库、WebSocket 推送、多实例路由、离线补齐 | 商品数据（调用 Core 的内部接口） |
| Search | 消费商品事件写 ES；中文检索、高亮、联想、游标翻页 | 权威数据（ES 宕机时 Core 降级查 MySQL） |
| RuoYi | 后台权限、审计、审核页面 | 直接写业务库（一律走 Core / Marketing 的内部接口） |

## 2. 数据归属

每个服务一个库、一个最小权限账号，跨服务只走接口或消息，不跨库查询。

| 库 | 账号权限 | 写入方 |
|---|---|---|
| `starhub_demo` | Core：大多数表只读 + 按表授予 INSERT / UPDATE | Core |
| `starhub_marketing` | SELECT, INSERT, UPDATE（无 DELETE） | Marketing |
| `starhub_im` | SELECT, INSERT, UPDATE | IM |
| Redis | 会话、Lua 预占、限流桶、IM 节点路由、扫码票据、详情缓存 | 各服务各用前缀 |

## 3. 一次请求怎样流过系统（V0.15 全链路请求号）

```mermaid
sequenceDiagram
  participant B as 浏览器
  participant G as Gateway
  participant MK as Marketing
  participant RS as Redis Stream
  participant MQ as RabbitMQ
  participant WK as 发券 Worker
  B->>G: POST /api/v1/marketing/campaigns/{id}/claims
  Note over G: 生成 UUID 请求号（忽略客户端自带的）<br/>写入 X-Request-Id 请求头与响应头
  G->>MK: X-Request-Id: r1
  Note over MK: MDC requestId=r1<br/>日志: requestId=r1 POST ... status=202
  MK->>RS: Lua 预占 + XADD {requestId, traceId=r1}
  MK-->>B: 202 + X-Request-Id: r1
  RS->>MQ: relay 发布，AMQP correlationId=r1
  MQ->>WK: EventInbox 取出消息，MDC requestId=r1
  Note over WK: 日志: [r1] claim ... result=ISSUED
```

- **同步链路**：网关生成请求号 → 下游服务的过滤器 `RequestIds.accept()` 接受合法 UUID（否则重新生成，防止日志注入）→ 放入 MDC，日志格式 `%5p [%X{requestId}]` → Feign 拦截器把它带给下一个服务（IM → Core、Core → Search、Marketing → Core）。
- **异步链路**：Core 的 outbox 表与营销的 Redis Stream 都保存 `trace_id`，转发到 RabbitMQ 时写入 AMQP `correlationId`；消费端 `EventInbox` 在处理每条消息时把它放回 MDC。
- **排查**：`infra/trace.ps1 -Id <请求号>` 在全部日志里按文件列出这个请求的每一行。日志里只有方法、路径（不带查询串）、状态码和耗时，不记录令牌、Cookie 和消息正文；验收脚本会扫描确认。

## 4. 正确性靠什么

| 场景 | 机制 |
|---|---|
| 预约只成功一次 | 条件 `UPDATE ... WHERE status='ON_SALE' AND version=?` + 生成列唯一索引；`Idempotency-Key` 与订单同一事务 |
| 抢券不超发 | Redis Lua 原子预占 → Stream → RabbitMQ → MySQL 事务（唯一约束 + 行锁 + `remaining>0`），提交后才 ACK；epoch 栅栏挡住旧实例 |
| 消息不丢不乱 | 先落库再推送；会话内 `seq` 连续；客户端发现缺口按 `afterSeq` 补齐 |
| 抢单 / 报名 / 核销 | 都是一条带前置条件的更新，影响行数为 0 就是失败 |
| 扫码登录 | Redis Lua 状态机，确认后的第一次轮询原子地标记“已用” |

## 5. 故障与恢复（V0.15 新增的运维能力）

| 能力 | 脚本 | 做什么 |
|---|---|---|
| 备份 | `infra/backup.ps1` | `mysqldump --single-transaction` 逐库导出；`manifest.json` 记录 SHA-256 与每张表的精确行数 |
| 还原 | `infra/restore.ps1` | 先核对校验和（被改过的备份拒绝还原）；目标库已存在时不加 `-Force` 拒绝覆盖；`-Map 源=目标` 还原到新库；还原后逐表核对行数 |
| 部署 | `infra/deploy.ps1` | 把 JAR 复制为带时间戳与哈希的版本，停掉旧进程（只停自己启动的那个）、启动新版本、轮询健康检查 |
| 自动回滚 | 同上 | 健康检查超时或进程提前退出 → 记 `UNHEALTHY`，自动切回上一个版本（退出码 2） |
| 手动回滚 | `infra/deploy.ps1 -Rollback` | 切回上一个版本并做健康检查 |
| 追踪 | `infra/trace.ps1 -Id` | 见第 3 节 |

`infra/test-v15.ps1` 在隔离环境里把这些全部真实跑一遍，结果见 [V0.15 报告](18-v15-report.md)。

## 6. 交付物

| 端 | 构建 | 发布 |
|---|---|---|
| 服务端 5 个 JAR | `mvn -f server/pom.xml package` | GitHub Release 附件 `starhub-server-*.zip`（含 infra 脚本与 SQL） |
| 网页端 / 管理后台 | `vite build` | Release 附件；网页端另有 GitHub Pages 在线体验版（`VITE_DEMO=1`，浏览器内模拟后端） |
| H5 / 微信小程序 | `uni build` | Release 附件 |
| Windows 桌面端 | `tauri build`（NSIS） | Release 附件 `StarHub_*_x64-setup.exe` |

CI（`.github/workflows/build.yml`）每次推送都跑：仓库卫生检查、服务端与后台 `mvn verify`、三个前端的类型检查与构建、Windows 上的桌面端构建与 `cargo test`。
