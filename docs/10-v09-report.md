# V0.9 商品即时聊天 · 交付报告

> 执行：Claude Code（开发子代理）。复核：Codex 主代理。日期：2026-12-13。
> 状态只用 PASS / FAIL / BLOCKED / NOT RUN 四种。没有实际运行的项目一律标为 NOT RUN，不写成通过。
> 未提交 Git，未推送，未打标签。所有构建都在临时副本 .local/qa09 中进行；该副本保留了 infra、tests 等目录。验收使用临时库和临时端口，结束后已清理。

**结论**：全部后端模块 verify 通过（132 个用例）；前端类型检查与构建通过；V0.9 隔离验收在静态模式和 Nacos 模式下都全部 PASS（28 项检查加 Playwright 4/4）；V0.8 领券与核销回归 PASS。test-orders 的浏览器部分为 BLOCKED，千人压测和 v06/v07 全量回归为 NOT RUN，原因见第 11、15 节。

## 1. 已完成功能

| 范围 | 内容 |
|---|---|
| IM 服务 | 新增独立模块 server/im（Spring Boot 4.1.3，端口 8140）。使用独立逻辑库 starhub_im，账号只有 SELECT、INSERT、UPDATE 权限。支持 Nacos 注册发现（starhub-im），提供健康检查、请求日志和 start/stop/im.ps1 脚本，有静态模式和 Nacos 两种运行方式 |
| 网关 | im 路由同时转发 HTTP 和 WebSocket，转发前去掉 Cookie、X-User-Id 等伪造身份头。新增 WebSocket 来源白名单，以及发送、创建会话、申请票据三条按用户计数的限流规则 |
| 会话 | 商品详情页增加“联系卖家”。同一（校区、商品、买家、卖家）只有一个会话，重复点击和并发点击都返回同一个。不能和自己发起会话，不能跨校区。会话列表显示对方、商品名、图片、价格、最后一条消息、时间和未读数 |
| WebSocket | 一次性票据放在第一帧里认证，URL 不带凭据；校验设备会话。支持心跳、版本摘要、增量同步和送达回执。带退避和抖动的自动重连，页面切回前台或网络恢复时立即重连。实时推送文字和商品卡片；同一账号的多个设备都会收到；跨实例推送通过 Redis 路由 |
| 可靠性 | MySQL 持久化，每个会话的 seq 连续无空洞。clientMsgId 保证幂等：同键同内容重放原消息，同键不同内容或不同会话返回 409。消息和 outbox 在同一个事务里写入，提交后推送，失败时由 relay 退避重试。客户端按 seq 去重，乱序时先缓冲，发现空洞后按页补齐，离线后增量同步，断线后自动恢复。已读游标只前进，并以会话末尾为上限 |
| 学生端 | 消息中心（列表加聊天），导航栏未读角标。聊天页有会话列表、气泡和时间分隔、商品卡片，消息状态分为发送中、已发送、已送达、已读、失败可重试。向上加载历史时保持阅读位置；阅读旧消息时，新消息只显示“N 条新消息”提示，不强制滚动。断网时显示提示，恢复后自动补齐。适配桌面和 390px 手机（手机上聊天全屏），沿用星集现有配色和圆角 |
| 权限 | 第三人无法查询、读取、发送、标记已读或订阅他人会话；伪造的送达帧会被丢弃。发送者身份只取自 token。退出登录或移除设备后连接以 4401 关闭，切换账号会清空状态。内容在前端只按文本渲染，日志里没有 token、票据或聊天内容 |
| 规则 | 卡片只接受商品编号，快照由服务端从 Core 生成。在售、已预约、已售出的商品可以继续聊天（页面有提示）。下架、待审核、被驳回或不存在的商品，会话只读并隐藏实时价格。卡片只能发同校在售商品 |
| 兼容性修复 | nacos.ps1 原来使用 Start-Process -Environment 和 RandomNumberGenerator.GetBytes，nacos-config.ps1 使用 -SkipHttpErrorCheck，这些都只有 PowerShell 7 才支持，现已改为 5.1 也能运行的写法。native-start.ps1 在 NoDefaultCurrentDirectoryInExePath=1 时找不到 .bat，改为显式 .\ 路径 |

## 2. 新增和修改的文件

新增：

- server/im/pom.xml，src/main/resources/application.yml，application-nacos.yml
- server/im/src/main/java/com/starhub/im/：ImApplication、ImController、ImGuard、StudentToken、Tickets、ChatSocket、SocketConfig、Router、Dispatcher、Outbox、Chats、Directory、CoreClient、Views、ApiErrors
- server/im/src/test/java/com/starhub/im/：ChatsTest（15）、ImContextTest（5，两个应用实例共用 H2 和测试 Redis，加一个 Core 桩）、TestDb、TestRedis
- server/core/src/main/java/com/starhub/core/ImSupportController.java、ImSupportMapper.java（只读内部接口 /internal/im/listings/{id}、/internal/im/users/{id}）
- infra/im.sql、infra/im.ps1、infra/test-v09.ps1
- apps/web/src/im/：engine.ts（纯 TS 同步引擎）、client.ts（连接与状态）、format.ts、Messages.vue、Chat.vue、Thumb.vue、im.css
- apps/web/tests/chat.spec.ts
- tests/v09/：lib.mjs、chat-check.mjs、engine.test.mjs
- docs/10-v09-report.md

修改：

- server/pom.xml：加入 im 模块
- server/core/.../StudentSecurity.java：/internal/im/** 与 /internal/metrics 一样，必须带内部密钥（ROLE_INTERNAL）
- server/gateway/src/main/resources/application.yml：增加 im 路由、websocket.allowed-origins 和 3 条 IM 限流规则；application-nacos.yml 增加 im.uri: lb://starhub-im
- server/gateway/src/test/.../GatewayContextTest.java：新增 imRouteCarriesHttpAndWebSocketUpgrades
- apps/web/src/Market.vue：消息入口与未读角标、#messages 路由、“联系卖家”；apps/web/vite.config.ts：代理 ws: true
- infra/db.ps1：执行 im.sql，创建 starhub_im 账号；infra/start.ps1：启动 IM，检查 8140 端口和 IM 健康；infra/stop.ps1：停止 IM
- infra/nacos.ps1、infra/nacos-config.ps1、infra/native-start.ps1：兼容 PowerShell 5.1（见第 14 节）
- README.md：新增 V0.9 一节

没有改动 Core、营销、若依的表结构，也没有改动 Merchants.java（V0.8 的并发核销修复原样保留）。

## 3. 数据库结构（infra/im.sql，可重复执行）

| 表 | 关键列与约束 | 作用 |
|---|---|---|
| conversation | pair_key UNIQUE（campus:listing:小id:大id），campus_id，listing_id，buyer_id，seller_id，listing_title / price_cent / image（开会话时的快照），last_seq，last_message_at；CHECK buyer≠seller，CHECK last_seq≥0 | 唯一会话；last_seq 在这一行的行锁下分配 |
| conversation_member | PK(conversation_id,user_id)，role BUYER/SELLER，display_name，read_seq；INDEX(user_id,conversation_id) | 恰好两名成员；已读游标 |
| message | UNIQUE(conversation_id,seq)，UNIQUE(sender_id,client_msg_id)，type TEXT/LISTING_CARD，body ≤4000（文字或卡片快照 JSON），request_hash（SHA-256） | 历史与离线同步的唯一事实来源 |
| outbox | event_id UNIQUE，type MESSAGE/READ/CONVERSATION，recipients，state PENDING/SENT，attempts，next_attempt_at；INDEX(state,next_attempt_at,id) | 与业务同事务写入的推送事件，保留作审计 |

所有时间按 UTC 以 DATETIME(3) 存储。IM 账号没有 DELETE 和 DDL 权限，test-v09.ps1 会检查 SHOW GRANTS。

## 4. 架构图

~~~mermaid
flowchart LR
  subgraph Browser[学生浏览器 Vue]
    UI[消息中心 / 聊天页] --> CL[client.ts 连接与状态]
    CL --> EN[engine.ts 按 seq 去重、缓冲、补洞]
  end
  CL -- HTTP /api/v1/conversations/** --> GW[网关 8080<br/>限流 · 去伪造身份头 · WS 来源白名单]
  CL -- WS /api/v1/im/ws 第一帧票据 --> GW
  GW -- 静态 URI 或 lb://starhub-im --> IMA[IM 实例 A]
  GW --> IMB[IM 实例 B]
  IMA & IMB -- JDBC 账号 starhub_im --> DB[(MySQL starhub_im<br/>conversation · member · message · outbox)]
  IMA & IMB -- 会话校验 starhub:v2:sid:* · 票据 · 路由 ZSET · 节点频道 --> R[(Redis)]
  IMA & IMB -- Feign + 内部密钥 --> CORE[Core /internal/im/**<br/>商品与用户只读]
  CORE --> CDB[(MySQL starhub_demo)]
  IMA & IMB -. 注册 .-> N[Nacos 可选]
~~~

## 5. WebSocket 流程

~~~mermaid
sequenceDiagram
  participant B as 浏览器
  participant G as 网关
  participant I as IM 实例
  participant R as Redis
  B->>G: POST /api/v1/im/tickets（Bearer）
  G->>I: 转发（限流 im-ticket-user）
  I->>R: 校验 sid 会话；SET sha256(ticket) → uid:sid PX 30000
  I-->>B: {ticket, path:/api/v1/im/ws}
  B->>G: WS 握手（Origin 必须在白名单，URL 无凭据）
  G->>I: Upgrade
  B->>I: {"t":"auth","ticket"}（5 秒内）
  I->>R: GETDEL（只能用一次）
  I->>R: ZADD route:{uid} nodeId 过期时间
  I-->>B: {"t":"ready",node,userId,heartbeatMs}
  B->>I: ping（先取基准摘要）+ sync
  loop 每 20 秒
    B->>I: ping
    I-->>B: pong{v}；v 变了客户端就发 sync
  end
  loop 每 2 秒（服务端巡检）
    I->>R: 批量 HGET sid（会话没了就 4401）；刷新路由；65 秒没有帧就 4408；超过最长连接时间就 4002
  end
~~~

关闭码与客户端的处理：4401 时先发一个普通请求，由 auth.ts 尝试刷新令牌，刷新失败就回到登录页；4408、1006 等按 1、2、4、8、16、30 秒加 ±20% 抖动重连；4002 和 1001 在 0.3 到 1 秒内重连。

## 6. 发送时序

~~~mermaid
sequenceDiagram
  participant S as 发送方浏览器
  participant I as IM 实例 A
  participant DB as MySQL
  participant R as Redis
  participant J as IM 实例 B
  participant P as 接收方浏览器
  S->>S: 本地插入 pending（clientMsgId）
  S->>I: POST messages {clientMsgId,type,body}
  I->>DB: 成员校验；按 (sender, clientMsgId) 预查，命中则重放或返回 409
  I->>I: Core 商品状态（只读会话返回 409 READ_ONLY）
  I->>DB: BEGIN；SELECT last_seq FOR UPDATE；再查一次 clientMsgId
  I->>DB: INSERT message(seq=last+1)；UPDATE last_seq；发送方 read_seq=seq；INSERT outbox
  I->>DB: COMMIT
  I-->>S: {message, replayed:false}（pending 按 clientMsgId 合并）
  I->>I: afterCommit → 推送线程池
  I->>R: ZRANGE route:{接收方}
  I->>R: PUBLISH node:B {users, frame}
  R->>J: 消息
  J-->>P: {"t":"msg",c,m}
  P->>J: {"t":"delivered",c,seq}（转给发送方）
  I->>DB: outbox SENT（推送失败则 retryLater，由 relay 重试）
~~~

## 7. 幂等与可靠性设计

- 唯一会话：pair_key 唯一键。并发创建时只有一条能插入，其余捕获唯一冲突后按 pair_key 重新读取（最多重试 40 次，每次等 25ms）。
- 连续 seq：每个会话的 seq 在会话行的 FOR UPDATE 锁下分配，last_seq 的 UPDATE 还带了 last_seq=? 条件作双保险，另有 UNIQUE(conversation_id,seq)。
- clientMsgId：UNIQUE(sender_id, client_msg_id)。request_hash 对会话、类型和提交内容（文字或商品编号）做哈希，同键不同请求返回 409 CLIENT_MSG_ID_REUSED。会先预查一次，拿到行锁后再查一次。如果撞上唯一冲突，就按键重读后重放。
- 事务边界：消息、last_seq、发送方 read_seq 和 outbox 在一个事务里，任何一步失败整体回滚，不会消耗 seq（test-v09 Fault 3 实测）。
- 提交后推送：TransactionSynchronization.afterCommit 只把 outbox id 交给线程池。推送路由返回后才标记 SENT；失败按 2 秒起、最长 30 秒的退避重试。每秒运行的 relay 用租约领取到期的 PENDING 行，实例宕机遗留的行由其他实例接手。
- 至少一次推送：客户端按 (conversation, seq) 去重，所以重复推送无害。推送丢失时，客户端通过 seq 空洞、sync 帧或 ping 摘要变化都能发现，并按页补齐。
- 已读：UPDATE … SET read_seq=LEAST(?, last_seq) WHERE read_seq < 目标，所以游标只前进；只有真的前进了才写 READ 事件。

## 8. 离线同步

~~~mermaid
sequenceDiagram
  participant C as 客户端 engine
  participant I as IM
  Note over C: 断线（网络、实例宕机、4002）
  C->>I: 退避重连：新票据 → auth → ready
  C->>I: ping（基准摘要）
  C->>I: sync
  I-->>C: items [{c,lastSeq,readSeq,peerReadSeq}]
  loop 每个 lastSeq > 本地 last 的已打开会话
    C->>I: GET messages?afterSeq=last&limit=50
    I-->>C: items（升序）, hasMore
    C->>C: merge：重复丢弃，连续追加，超前缓冲
  end
  Note over C: 补齐期间推送照常到达：<br/>seq=last+1 直接追加，更大的先缓冲，补齐后一起并入
  C->>I: 列表摘要不一致的会话 GET /conversations/{id}；GET /im/unread
~~~

会话列表的未读数和最后一条消息由推送增量更新。遇到不连续或不确定的情况，就重新请求该会话（请求合并在 200ms 内）以得到准确值。总未读数以服务端 /im/unread 为准。

## 9. 多实例路由

- 每个实例启动时生成随机 nodeId，订阅自己的 Redis 频道 starhub:im:node:{nodeId}。
- 用户在某个实例上有连接时，ZSET starhub:im:route:{userId} 里就有这个 nodeId，分数是过期时间（巡检时续期，TTL 45 秒）。用户在该实例的最后一个连接关闭时，立即 ZREM。
- 推送时按接收方查 ZSET：本实例的连接直接写，其他实例每个节点发一次 PUBLISH。消息里带接收方列表，对方实例只写给这些用户在本地的连接。
- 实例崩溃后，它的路由项最多再留 45 秒，发往它的推送丢失；客户端重连到其他实例后用 sync 补齐，消息不会丢。这一过程由 test-v09 Fault 4 和 ImContextTest 验证。
- Nacos 模式：IM 注册为 starhub-im，网关按 lb://starhub-im 在两个实例之间负载均衡，IM 用 lb://starhub-core 调用 Core。

## 10. 权限模型

| 检查 | 位置 |
|---|---|
| Bearer token（HS256，iss/aud/exp）加 Redis 设备会话 sid | ImGuard（与营销服务同一套校验方式） |
| 写请求必须带 X-StarHub-Client: web；Sec-Fetch-Site 存在时必须为 same-origin | ImGuard |
| 会话成员与校区（不是成员一律返回 404，不透露会话是否存在） | Chats.member |
| 发送者、seq、会话编号都由服务端决定，客户端提交的这些字段会被忽略 | Chats.send |
| WebSocket：来源白名单（网关和 IM 两层）、一次性票据（30 秒，GETDEL）、没有按编号订阅，只推送给 outbox 中记录的成员；送达帧会校验成员关系和 seq 上限 | SocketConfig、Tickets、ChatSocket |
| 退出登录、移除设备、会话过期：巡检发现 sid 不存在就以 4401 关闭 | ChatSocket.sweep |
| Core 内部接口必须带内部密钥，网关不转发 /internal/** | StudentSecurity、网关路由 |
| 前端只用 {{ }} 文本插值渲染，没有 v-html | Chat.vue、Messages.vue |
| 日志只记录方法、路径、状态、会话编号和 seq，不记录 token、票据或消息正文 | ImGuard、Chats、ChatSocket |

## 11. 实际运行的测试与结果

运行环境：Windows 11，Windows PowerShell 5.1.26100（本机没有 pwsh），JDK 25（编译目标 21），Maven 3.9 离线，Node 24.18，Edge（Playwright channel msedge）。MySQL 是我用 `mysqld --no-defaults` 在 13306 临时起的本地实例（datadir .local/mysql），测试库每次随机生成（shv09<16 位十六进制>，IM 库后缀 i），结束后删除。Redis 用独立端口 16384。正常开发库、正常 Redis 6379、OSS、ES 索引都没有碰。

| # | 测试 | 命令 / 位置 | 结果 |
|---|---|---|---|
| 1 | 全部后端模块 Maven verify（Surefire 实跑） | `mvn -B -ntp -o -f server/pom.xml verify`（在 .local/qa09 副本中，日志 .local/qa09-verify.log） | **PASS**：132 个用例全部通过：common-file 1、core 40、gateway 13、search 6、marketing 52、im 20（ChatsTest 15 + ImContextTest 5） |
| 2 | 前端类型检查 | `cd apps/web; npx vue-tsc --noEmit` | **PASS** |
| 3 | 前端构建 | `npx vite build`（输出到临时目录） | **PASS**：1686 个模块，JS 156.6 kB / gzip 57.9 kB |
| 4 | 同步引擎单测 | `node --test tests/v09/engine.test.mjs` | **PASS** 9/9，包括 200 轮随机乱序、重复、丢失推送 |
| 5 | PowerShell 语法 | PS 5.1 `[Parser]::ParseFile` 检查 infra/*.ps1 共 20 个 | **PASS**：0 个错误，全部是纯 ASCII |
| 6 | V0.9 隔离验收（静态模式） | `powershell -File infra/test-v09.ps1 -ServerRoot .local/qa09/server` | **PASS**：28 项检查加 Playwright 4/4，exit 0（日志 .local/qa09-v09-static.log）。最后一次运行用的是最终代码 |
| 7 | V0.9 隔离验收（Nacos 模式） | 同上加 `-Nacos`（Nacos 用 infra/nacos.ps1 在 5.1 下启动，测试使用独立 group） | **PASS**：28 项加 Playwright 4/4，exit 0（.local/qa09-v09-nacos.log）。这次运行时 Chat.vue 还没做最后的样式调整（逐条时间改为只在最后一条显示），之后没有再跑 Nacos 模式 |
| 8 | V0.8 营销回归（领券、核销、并发核销、故障恢复） | `powershell -File infra/test-v08.ps1 -ServerRoot .local/qa09/server -SkipLoad` | **PASS**：41 项，exit 0（.local/qa09-v08-regress.log）。其中“8 个同键并发核销 → 1 条核销 + 7 次重放”通过，Merchants.java 的修复没有退化 |
| 9 | V0.8 千人压测阶段 | test-v08 不带 -SkipLoad | **NOT RUN**：与 V0.9 无关，耗时很长，这次跳过 |
| 10 | 订单回归 test-orders.ps1 | `powershell -File infra/test-orders.ps1 -ServerRoot .local/qa09/server` | 接口部分 **PASS**（50 个买家 → 1 单成功 49 冲突、重放、隔离、卖家取消、8 次并发重试、两种过期路径）。浏览器部分 **BLOCKED**：脚本要求 5173 上有完整运行的正常环境，而启动正常环境会写正常演示库，这次没有启动。V0.9 验收的 regress 阶段已覆盖下单、重放、取消 |
| 11 | 学生端、商户端旧的 Playwright 用例（market/merchant） | — | **NOT RUN**：没有改动这些页面的逻辑。Market.vue 只增加了入口和按钮，已由 chat.spec.ts 覆盖 |

test-v09 的 28 项检查（静态模式最后一次运行，原文）：

```
✓ health public, 401 without/with bad token, 403 for foreign writes, 404 elsewhere
✓ 50 concurrent opens over IM a+b -> 1 conversation, 2 members (314 ms)
✓ self, other campus, pending, sold, missing and malformed listings refused; no rows written
✓ 100 retries over IM a+b -> 1 row, 1 outbox event, 99 replays (192 ms)
✓ same key with other content, type or conversation -> 409 CLIENT_MSG_ID_REUSED
✓ sender/seq/conversation from the client ignored; HTML kept verbatim as text; text rules enforced
✓ card snapshot from Core (forged title/price/image ignored); pending/sold/other campus/missing -> 409
✓ view/page/send/read -> 404, absent from list and sync, no pushes, forged delivered ignored
✓ unread 5 -> read 3 -> 2; backwards ignored; 999 capped at 5; peerReadSeq 5; reply unread for seller
✓ RESERVED/SOLD: chat allowed with notice; DRAFT: read-only, live facts hidden, history kept; back on sale
✓ 80 concurrent sends through the gateway: 40 stored, 40 x 429 with Retry-After
✓ buyer@a -> seller@b and buyer phone@b; delivered and read receipts routed back to a; ping digest changes
✓ 200 messages in 2069 ms; seq 1..201 gap-free; per-sender order kept; 3 sockets equal DB; push p95 32 ms
✓ 50 offline + 9 concurrent messages caught up in 5 pages of 10; equals DB, no gap, no duplicate
✓ history loaded upward in 5 pages to seq 1
✓ device removal -> 4401 on that device only; logout -> 4401; old tokens refused
✓ ticket single use (replay on another instance -> 4401), frames before auth -> 4401, silence -> 4408
✓ page origin 5182 accepted, foreign origin 403 at gateway and IM
✓ ticket + socket through the gateway receive pushes from instance b
✓ me, listing detail, campus isolation, search (degraded=true), order reserve/replay/cancel
✓ 60 messages: 42 frames, 9 duplicates, out of order true, gaps 26; engine equals DB; outbox drained (max attempts 3)
✓ 6 messages committed, 3 first pushes failed, all delivered by the outbox relay
✓ failure after insert rolled back message, seq and outbox event
✓ retry with the same clientMsgId after the rollback stored it once with the next seq
✓ conversation ready, buyer has seq 1
✓ 20 messages pushed through b while a is down; 10 more while the buyer is offline
✓ after the restart of a the buyer resynced 30 missed messages from seq 2; no stuck outbox rows
✓ no JWT, ticket, session id or chat text in .local/v09-*.log|err (504 messages written by the run)
```

Playwright（tests/chat.spec.ts，两个独立浏览器上下文，真实链路：Vite 5182 → 网关 8084 → IM 8141/8142）：

| 用例 | 结果 |
|---|---|
| 两个浏览器实时聊天：联系卖家、未读角标、已读回执、商品卡片、断网失败重试、HTML 不执行 | PASS |
| 历史消息向上加载保持阅读位置；阅读旧消息时新消息不强制滚动 | PASS |
| 390px 手机：会话列表与全屏聊天、无横向滚动 | PASS |
| 切换账号清空聊天状态；被移除的设备退出登录 | PASS |

任务书场景对照：

| 场景 | 覆盖位置 | 结果 |
|---|---|---|
| 两个真实浏览器聊天 | Playwright 1 | PASS |
| 50 并发创建 → 1 个会话 | functional | PASS |
| 100 并发重试 → 1 行 | functional | PASS |
| 双方各 100 条，结果与数据库一致 | realtime | PASS |
| 离线 50 条，每页 10 条，同步期间有新消息 | offline | PASS |
| 两个用户连在不同 IM 实例 | realtime（a/b）、ImContextTest | PASS |
| IM 实例崩溃与恢复 | Fault 4（直接杀进程） | PASS |
| 推送重复、乱序、丢失 | Fault 1、engine 单测 | PASS |
| 第三人 | functional、ChatsTest | PASS |
| 退出登录、移除设备、切换账号 | sessions、Playwright 4 | PASS |
| 已读与未读 | functional、Playwright 1 | PASS |
| 桌面与 390px | Playwright 1–3 | PASS |
| 认证、商品、订单、搜索回归 | regress，test-orders 接口部分 | PASS |
| 领券与核销回归 | test-v08 -SkipLoad | PASS |
| 回滚、提交后推送失败、重放、同键不同内容、非法卡片、不可信文本 | Fault 3、Fault 2、functional | PASS |

## 12. 并发数据

来自 .local/v09-metrics.json（静态模式最后一次运行）和 .local/v09-metrics-nacos.json，单机，两个 IM 实例：

| 场景 | 静态模式 | Nacos 模式 |
|---|---|---|
| 50 并发创建会话（分到 a/b） | 1 个会话；总耗时 314ms；p50 116 / p95 311 / max 312 ms | 1 个会话；602ms；p50 160 / p95 572 ms |
| 100 并发同键重试 | 1 行消息、1 条 outbox、99 次重放；192ms；p50 152 / p95 187 ms | 1 行、1 条、99 次；416ms；p95 402 ms |
| 经网关并发发送 80 条（每用户 40 条/窗口） | 40 条成功，40 次 429 并带 Retry-After | 41 条成功，39 次 429（令牌桶有补充，属正常） |
| 双方同时各发 100 条 | 2069ms；seq 连续；发送延迟 p50 19 / p95 27 / max 47 ms；推送延迟 p50 25 / p95 32 / max 52 ms；outbox 剩余 0 | 2824ms；发送 p95 39 ms；推送 p95 47 ms |
| 离线补齐 | 50 条离线，补齐期间又到 9 条，每页 10 条共 5 页 | 相同 |
| 推送故障注入（60 条） | 实际收到 42 帧，其中重复 9 帧，乱序缓冲 40 次，同步前空洞 26 个；最终与数据库一致；outbox 最多重试 3 次 | 44 帧，重复 9，空洞 24，最多重试 4 次 |

延迟数据只用来看相对水平：所有组件都在同一台开发机上，同时还开着 Vite 和 Edge。

## 13. 截图

由 Playwright 自动截取，已复制到 docs/v09-screens/。我逐张看过：桌面布局两栏，手机端聊天全屏；HTML 显示为原文；卡片显示“发送时价格”。

| 文件 | 内容 |
|---|---|
| desktop-buyer-chat.png | 买家桌面：HTML 原文显示，卖家回复，商品卡片，最后一条“已送达” |
| desktop-seller-chat.png | 卖家桌面视角 |
| desktop-buyer-badge.png | 买家导航栏未读角标“2” |
| desktop-buyer-offline-failed.png | 断网：失败气泡、“重试”、离线提示条 |
| desktop-history.png | 向上加载历史后的阅读位置 |
| desktop-new-message-pill.png | 阅读旧消息时出现“1 条新消息”提示，不自动滚动 |
| mobile-list.png / mobile-chat.png / mobile-detail-contact.png / mobile-market-badge.png | 390px：会话列表、全屏聊天、详情页“联系卖家”、首页角标 |

## 14. 发现的问题与修复

| 问题 | 原因 | 修复 |
|---|---|---|
| 真实 MySQL 上心跳 ping 一直失败（BadSqlGrammarException），浏览器显示“离线”，Playwright 1 失败 | 同步摘要 SQL 用了别名 `reads`，这是 MySQL 保留字；H2 能接受，所以单测没发现 | 别名改为 seq_sum / read_sum / peer_sum；chat-check realtime 增加“ping 摘要格式正确、无变化时稳定、有变化时改变、连接不断”的断言 |
| fail-after-insert 故障注入返回 500 | 抛的是 IllegalStateException | 改为 DataAccessResourceFailureException，统一返回 503；ChatsTest 同步修改 |
| chat-check 中两个期望值写错 | 和自己开会话应为 400（参数错误），下单应为 201 | 按服务端实际契约改了测试（服务端没改） |
| test-v09 的 Fault 2 标题与实际不符 | 注入方式是“每 2 次发布失败 1 次” | 修改标题 |
| 前端 timelineOf 返回的是非响应式对象 | `??=` 返回的是原始对象，不是 reactive 代理 | 写入后从 `im.timelines[id]` 读回 |
| 网关 WebSocket 握手 403 | SCG 默认只允许同源 | 配置 `spring.cloud.gateway.server.webflux.websocket.allowed-origins`，取值来自 STARHUB_WS_ORIGINS |
| Maven 离线缺少 websocket 依赖 | 本地仓库里没有 | 用临时 settings 联网下载一次，之后都用 -o |
| nacos.ps1 在 5.1 下无法启动 | `Start-Process -Environment` 和静态 `RandomNumberGenerator.GetBytes` 只有 PS7 才有 | 改为临时设置并恢复环境变量，用 RandomNumberGenerator.Create().GetBytes |
| nacos-config.ps1 在 5.1 下报错 | `-SkipHttpErrorCheck` 只有 PS7 才有 | 新增 Invoke-Nacos，捕获 WebException |
| nacos / start / admin-start / im 读取 java.home 在 5.1 下中断 | 5.1 在 ErrorActionPreference=Stop 时把原生命令的 stderr 当成终止错误 | 在局部作用域里临时改为 Continue（与 test-v0x 的写法相同） |
| native-start.ps1 找不到 rabbitmq-server.bat | 本机设置了 NoDefaultCurrentDirectoryInExePath=1 | 改为 `cmd /d /c .\xxx.bat` |
| 聊天界面每条气泡都显示时间，显得杂乱；手机上输入框占位文字换行 | 设计问题 | 时间只在分隔线和我的最后一条消息上显示（其余放在 title 里）；占位文字缩短为“输入消息，Enter 发送” |

以上修复都在当前工作区完成，并已同步到临时副本中重新验证。V0.8 的并发核销修复（Merchants.java）没有改动，回归通过。

## 15. 未完成与未运行项

| 项 | 状态 | 说明 |
|---|---|---|
| test-orders.ps1 浏览器部分 | BLOCKED | 需要在 5173 上运行完整的正常环境，会写正常演示库，所以没有执行。接口部分 PASS |
| test-v08 千人压测阶段 | NOT RUN | 与本版无关，这次用了 -SkipLoad |
| test-v06 / test-v07 全量回归 | NOT RUN | 本版没有改动其模块。core、gateway、search 的单测已在 verify 中通过 |
| Nacos 模式下最终 Chat.vue 的样式调整 | NOT RUN | 只改了模板中时间的显示位置。静态模式的最后一次运行（包括 Playwright）已覆盖 |
| 正常演示库升级到 starhub_im | NOT RUN | 按约束没有执行 db.ps1，它会重建演示库。用户首次使用时需要自己执行 `infra/db.ps1` 或单独运行 im.sql 并建账号 |
| 推送通知（浏览器 Notification、离线短信） | 未做 | 任务书没有要求 |
| 消息撤回、删除、举报、屏蔽 | 未做 | 不在 V0.9 范围内，见第 17 节 |
| 真正的多机部署压测 | NOT RUN | 只在单机上跑了两个实例 |

## 16. Codex 复核命令

先准备：本地有 MySQL 13306，不需要 Docker；Nacos 模式需要先运行 `infra/nacos.ps1`。

```powershell
# 1. 后端全部模块（建议在临时副本中运行，离线）
mvn -B -ntp -o -f server/pom.xml verify

# 2. 前端
cd apps/web; npx vue-tsc --noEmit; npx vite build --outDir $env:TEMP\starhub-web; cd ../..

# 3. 引擎单测
node --test tests/v09/engine.test.mjs

# 4. V0.9 隔离验收（静态 / Nacos），可用 -SkipUi、-SkipFaults 缩短
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v09.ps1 -ServerRoot <副本>/server
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v09.ps1 -ServerRoot <副本>/server -Nacos

# 5. V0.8 回归（需要 RabbitMQ：infra/native-start.ps1；从 PowerShell 启动，不要从 Git Bash）
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v08.ps1 -ServerRoot <副本>/server -SkipLoad

# 6. PS 5.1 语法检查
Get-ChildItem infra/*.ps1 | % { $e=$null; [void][Management.Automation.Language.Parser]::ParseFile($_.FullName,[ref]$null,[ref]$e); "$($_.Name) $($e.Count)" }
```

建议重点看这些代码：Chats.send（锁、幂等和事务边界）、Outbox 与 Dispatcher（提交后推送和 relay 租约）、Router（跨实例路由和崩溃窗口）、ChatSocket.sweep（会话失效时关闭连接）、engine.ts 的 receive/merge（去重、缓冲和补洞）。

## 17. V0.10 待办（未开始）

- 图片和文件消息（复用 OSS 私有对象与签名 URL），这次没有按任务书做。
- 举报、屏蔽、敏感词过滤，管理端查看会话（需要审计和授权）。
- 消息撤回（限时）、删除（只对自己隐藏）。
- 会话归档、置顶，会话列表分页（目前前端一次取最近的一批会话，服务端上限 100，没有游标翻页）。
- 浏览器通知与页面标题未读数提示，以及“已送达”的持久化（目前只是实时回执）。
- 多机部署时，路由 TTL 与 Redis 故障的降级策略（目前 Redis 不可用就无法推送，只能等客户端重连后 sync 补齐）。
- outbox 已发送行的清理任务（IM 账号没有 DELETE 权限，需要单独的运维账号或分区表）。
- 订单与会话联动（在聊天中下单、预约状态卡片）。
