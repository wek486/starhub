# StarHub 星集 · 开发与运维手册（V0.1～V0.10 详细说明，V0.15 运维）

> 项目首页见 [README](../README.md)。本文件保留各版本的启动、接口、一致性设计与验收细节。V0.11 跑腿与小程序见 [12-v11-report.md](12-v11-report.md)，V0.12～V0.14 见各自报告，整体架构见 [16-architecture.md](16-architecture.md)。

学生发布商品，若依审核通过后，同校同学可以预约。买卖双方线下面交，卖家确认交接后由买家确认收货。平台暂不收款。

## 在 Windows 启动

在仓库根目录使用 PowerShell 7。PATH 需要 JDK 21 或更高、Maven 3.9、Node.js 24、npm、MySQL 8 的 mysqld / mysql / mysqladmin 以及 redis-server / redis-cli。第一次构建需要联网。不要同时在 IDEA 启动相同服务。

默认使用北京 OSS 私有对象，读取 Windows 用户环境变量 OSS_ACCESS_KEY_ID 和 OSS_ACCESS_KEY_SECRET，密钥不要写进仓库。首次在新机器上运行时，如没有 OSS 凭据，先在 PowerShell 设置 $env:STARHUB_STORAGE='local'，使用 .local/uploads。仅本地模式无法查看已有云端图片。切回 OSS 模式后可同时读取本地和云端记录。

~~~powershell
./infra/start.ps1 -Build
~~~

已有 JAR 时用 ./infra/start.ps1。仅开发学生端可用 ./infra/start.ps1 -StudentOnly。停止整个项目用 ./infra/stop.ps1。后端修改后先停止再带 -Build 启动。仅用 -StudentOnly 停止时，MySQL、Redis 和若依会保留，8080 网关随学生端停止，期间管理端接口也会中断。

## V0.15 运维：请求号、备份还原、部署回滚

**请求号**：网关为每个请求生成 UUID，写入 `X-Request-Id` 请求头和响应头（客户端自带的会被替换）。Core、IM、营销服务接受合法的 UUID（否则重新生成），放进日志 MDC，日志前缀形如 `INFO [6f1c…]`，访问日志一行 `requestId=… METHOD /path status=… 12ms`（不记查询串）。Feign 调用和 RabbitMQ 消息（AMQP `correlationId`，来源是 outbox 的 `trace_id` 和营销 Stream 的 `traceId`）都会带上它。

~~~powershell
./infra/trace.ps1 -Id <请求号>                 # 在 .local 下全部 *.log 里查，按文件分组
./infra/trace.ps1 -Id <请求号> -Filter 'v15-*.log'
~~~

**备份与还原**（需要 `.local/db.key` 与 PATH 中的 mysqldump / mysql）：

~~~powershell
./infra/backup.ps1                                       # 默认 starhub_demo / starhub_marketing / starhub_im
./infra/backup.ps1 -Schemas starhub_demo -Out D:/backups
./infra/restore.ps1 -From .local/backups/<UTC 时间>      # 目标库已存在会拒绝
./infra/restore.ps1 -From <目录> -Map starhub_demo=starhub_demo_copy
./infra/restore.ps1 -From <目录> -Force                  # 先删再还原，慎用
~~~

`manifest.json` 记录每个 dump 的 SHA-256 与每张表的行数；还原前核对校验和，还原后逐表核对行数，任何不符都以非 0 退出。账号与授权不在备份里，还原演示库后运行 `infra/db.ps1` 重新授权。

**部署与回滚**：

~~~powershell
./infra/deploy.ps1 -Service core -Port 8100 -Jar server/core/target/core-1.0-SNAPSHOT.jar
./infra/deploy.ps1 -Service core -Port 8100 -Rollback
./infra/deploy.ps1 -Service search -Port 8120 -Jar <jar> -Health <一个返回 200 的地址>   # search 没有公开的健康接口，必须显式给出
~~~

每个版本复制到 `.local/deploy/<服务>/releases/<UTC>-<sha8>.jar`；`state.json` 记录当前版本、上一版本和进程（只会停止自己启动的进程）；`deploy.log` 追加 DEPLOY / HEALTHY / UNHEALTHY / ROLLED BACK。退出码：0 健康；2 新版本不健康、已回滚；3 失败且没有上一版本；4 回滚也失败。服务需要的环境变量（DB_URL 等）与 `start.ps1` 相同，由调用方设置；`-AppArgs` 传额外的 Spring 参数。

**隔离验收**：`infra/test-v15.ps1 -ServerRoot <副本>/server`，需要 MySQL 13306 与 RabbitMQ 5673；结果见 [18-v15-report.md](18-v15-report.md)。

**CI 与发布**：每次推送跑 `.github/workflows/build.yml`；推送 `v*` 标签时 `release.yml` 构建全部交付物并创建 GitHub Release；推送 main 时 `pages.yml` 把网页端以演示模式（`VITE_DEMO=1`）构建后推到 `gh-pages` 分支，由 GitHub Pages 提供（首次可能需要在 Settings → Pages 里选择 gh-pages 分支）。推送前可本地运行 `node tests/repo-check.mjs` 检查是否误提交了本地状态、密钥或非 ASCII 的 PowerShell 脚本。

## V0.10 Windows 桌面聊天端

apps/desktop 是 Tauri 2 桌面客户端：Rust 负责 HTTP、WebSocket、按账号隔离的 SQLite 缓存和文件传输，登录状态用 Windows DPAPI 加密保存。会话附件先存在 IM 数据库（本地存储，不写 OSS），说明见 server/im/FILES.md。默认连接本机网关 8080，可用环境变量 STARHUB_DESKTOP_PORT 改端口。

~~~powershell
cd apps/desktop; npm ci; npx tauri dev      # 开发
npx tauri build                              # 生成 src-tauri/target/release/bundle/nsis/*-setup.exe
~~~

隔离验收：先在 src-tauri 下运行 cargo build 生成调试版，再运行 `infra/test-v09.ps1 -DesktopTest`。交付报告见 docs/11-v10-report.md。

## V0.9 商品即时聊天

商品详情页多了“联系卖家”。买卖双方在“消息”里一对一聊天，可以发文字和商品卡片，顶部导航显示未读数。消息先写进 MySQL，再经过 outbox 推送到 WebSocket。断网、重连、换实例或推送丢失后，客户端都按序号补齐。本阶段不做图片、文件、群聊、语音视频、桌面端和小程序。

### 启动

~~~powershell
./infra/start.ps1 -Build      # db.ps1 执行 infra/im.sql（可重复），建 starhub_im 和 starhub_im 账号，再启动 IM 8140
./infra/im.ps1 -Stop          # 只停 IM（演示宕机）；./infra/im.ps1 重新启动，./infra/im.ps1 -Nacos 用 Nacos 注册
./infra/stop.ps1              # 连同 IM 一起停止
~~~

- IM 服务是独立模块 server/im（端口 8140），使用独立逻辑库 starhub_im。它的账号只有 starhub_im 的 SELECT、INSERT、UPDATE 权限，密码在 .local/im-db.key。IM 不读写 Core、营销和若依的表。商品与用户信息通过 Core 的只读内部接口 /internal/im/**（网关不转发）获取，并带内部密钥。
- 鉴权沿用 Core 的 access token 和 Redis 设备会话：退出登录或在“登录设备”里移除设备后，该设备的聊天连接会在 2 秒内以 4401 关闭。
- 网关新增 im 路由：/api/v1/im/**、/api/v1/conversations/**，同时转发 HTTP 和 WebSocket（Nacos 模式为 lb://starhub-im）。发送消息、创建会话、申请连接票据都按用户限流。
- PowerShell 版本：infra/test-v09.ps1、im.ps1、nacos.ps1、nacos-config.ps1、native-start.ps1、start.ps1、admin-start.ps1 在 Windows PowerShell 5.1 和 PowerShell 7 上都能运行（V0.9 已在 5.1.26100 实测）。test-v08.ps1（-SkipLoad）也在 5.1 上实测通过；test-v06/v07 仍按原说明用 pwsh。从 Git Bash 调用 test-v08 时 PATH 里的 tar 是 GNU tar，无法解压 JAR，请从 PowerShell 启动。

| 配置 | 默认 | 说明 |
|---|---|---|
| IM_DB_URL / IM_DB_USER / IM_DB_PASSWORD | 13306/starhub_im、starhub_im、db.ps1 生成 | IM 自己的库和账号 |
| STARHUB_IM_ORIGINS | http://127.0.0.1:5173,http://localhost:5173 | 允许建立聊天连接的页面来源（IM 侧） |
| STARHUB_WS_ORIGINS | 同上 | 网关 WebSocket 来源白名单 |
| starhub.im.heartbeat-ms / idle-timeout-ms | 20000 / 65000 | 客户端心跳间隔；超过空闲时间没有任何帧就以 4408 关闭 |
| starhub.im.max-connection-age-ms | 1800000 | 连接最长存活时间，到期以 4002 关闭，客户端换新票据重连 |
| starhub.im.text-limit | 1000 | 单条文字上限，按字符（码点）计算 |

### 接口与 WebSocket

| 接口 | 说明 |
|---|---|
| POST /api/v1/conversations {listingId} | 联系卖家。同一校区、同一商品、同一对买卖双方只有一个会话，重复点击返回原会话（created=false）。不能和自己聊；只有同校在售商品可以新建会话 |
| GET /api/v1/conversations?limit=50 | 会话列表：对方、商品快照、最后一条消息、时间、未读数 |
| GET /api/v1/conversations/{id} | 单个会话，带 Core 的实时商品状态、canSend 和提示语 |
| GET …/{id}/messages?afterSeq=&limit= / ?beforeSeq=&limit= | 增量同步 / 向上翻历史，单页最多 100 条 |
| POST …/{id}/messages {clientMsgId, type, body} | type 为 TEXT 或 LISTING_CARD。卡片的 body 只认商品编号；标题、价格和图片由服务端向 Core 查询后生成快照。同一个 clientMsgId 重试返回原消息（replayed=true），内容不同返回 409 CLIENT_MSG_ID_REUSED |
| POST …/{id}/read {readSeq} | 已读游标只前进，不会超过会话最后一条 |
| GET /api/v1/im/unread | 未读总数 |
| POST /api/v1/im/tickets | 一次性连接票据，30 秒内有效，只能用一次 |

~~~text
浏览器 → ws(s)://<页面同源>/api/v1/im/ws          （地址里不带任何凭据）
→ {"t":"auth","ticket":"…"}                       ← {"t":"ready","node":"…","userId":"1","heartbeatMs":20000}
→ {"t":"ping"}                                    ← {"t":"pong","v":"3.412.398.377"}   v 变了就发 sync
→ {"t":"sync"}                                    ← {"t":"sync","items":[{"c":"12","lastSeq":40,"readSeq":38,"peerReadSeq":40}]}
                                                  ← {"t":"msg","c":"12","m":{"id":"88","seq":41,"senderId":"3","type":"TEXT","text":"还在吗",…}}
                                                  ← {"t":"read","c":"12","u":"3","readSeq":41}
→ {"t":"delivered","c":"12","seq":41}             ← （对方）{"t":"delivered","c":"12","seq":41}
关闭码：4401 票据无效或会话已结束，4408 认证超时或心跳超时，4002 连接到期，1001 实例关闭
~~~

商品卡片与会话规则：商品在售、已预约、已售出时都可以继续聊天，页面提示“已被预约”或“已售出”。商品下架、待审核、被驳回或已不存在时，会话只能查看，不能发送，也不再显示实时价格。卡片只能发送同校在售的商品。点开卡片会重新打开商品详情页，可见性和最新价格以 Core 为准，卡片上显示的是“发送时价格”。

### 验收

~~~powershell
# 需要 MySQL 13306；不需要 RabbitMQ 和 Elasticsearch。可在 Windows PowerShell 5.1 或 PowerShell 7 运行
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v09.ps1 [-ServerRoot <副本>/server] [-Nacos] [-SkipUi] [-SkipFaults]
node --test tests/v09/engine.test.mjs   # 前端同步引擎单元测试（Node 22.18+）
~~~

脚本使用临时库 shv09<hex16> 与 shv09<hex16>i、Redis 16384、端口 8084/8116/8141/8142/5182，结束后全部清理。覆盖内容包括：并发创建会话和并发重试、双方各发 100 条、离线补齐、跨实例推送、多设备、推送丢失、重复与乱序、事务回滚、提交后推送失败、实例宕机恢复、第三人越权、退出登录与移除设备、两个浏览器实时聊天，以及桌面和 390px 截图。完整结果见 docs/10-v09-report.md。

## V0.8 门店核销、对账恢复与网关限流

学生领到的券可以到店核销：店员用自己的星集账号登录，页面上出现“门店核销”，输入顾客出示的 12 位券码，先查询再确认。领取链路补上了对账、异常处置和 Redis 丢失后的安全恢复。网关按用户、IP、活动和核销接口限流。本阶段不做支付、退款、付费秒杀、IM、完整商家入驻和独立商家 App。

### 启动与升级

~~~powershell
pwsh -NoProfile -File infra/native-start.ps1   # RabbitMQ
./infra/start.ps1 -Build                       # db.ps1 依次执行 marketing.sql 与 marketing-v08.sql（可重复）
./infra/admin-start.ps1                        # 若依；自动执行 admin-v07.sql、admin-v08.sql 菜单
~~~

- 数据库增量升级在 infra/marketing-v08.sql 里。每一步先查 information_schema 再改，已有 V0.7 库升级后结构与全新 V0.8 库一致，原有券、券码、领取记录和补偿记录全部保留（由 test-v08.ps1 比对）。新增的表有 shop_member、voucher_redemption、redeem_key、reconcile_run、ops_action；新增的列有 campaign.epoch、claim_request.epoch、claim_compensation.note；补偿状态多了 HELD 与 RESOLVED。
- 演示店员：student3 是校区 1“湖畔咖啡”的店员，student2 是校区 2“松林书屋”的店员，student1 只是普通学生。店员权限只来自 shop_member，不新增账号和密码。
- 网关现在要连 Redis 才能限流，默认使用演示 Redis 16379（STARHUB_REDIS_HOST / STARHUB_REDIS_PORT）。
- 回滚：停服务后换回 V0.7 的 JAR 即可。新增的表和列 V0.7 不读也不写。如果在 V0.8 下做过安全恢复，campaign.epoch 会大于 1，V0.7 的消费者会忽略这一列。核销过的券 state 为 REDEEMED，V0.7 页面仍显示为一张券。不要删除新增的表。

| 配置 | 默认 | 说明 |
|---|---|---|
| STARHUB_RATELIMIT_ENABLED | true | false 时网关不限流 |
| STARHUB_RATELIMIT_FAIL_MODE | local | Redis 不可用时的处理：local 每个网关实例各自按同样的规则用内存令牌桶兜底；open 全部放行；closed 返回 503 |
| STARHUB_TRUSTED_PROXIES | 127.0.0.1,::1 | 只有来自这些地址的 X-Forwarded-For 才被采信，取最右侧第一个不可信地址；其他情况下一律用 TCP 对端地址 |
| starhub.ratelimit.rules | 见下表 | 规则可配置，Nacos 模式下同样生效 |
| STARHUB_REDEEM_SHOP_LIMIT | 30 | 每个门店每秒的核销命令数，营销服务在确认店员身份后计数，Redis 故障时默认放行 |
| starhub.marketing.reconcile.ms / grace-ms | 60000 / 120000 | 定时对账间隔；Redis 有占位而 MySQL 尚无记录的请求，超过宽限期才算异常 |
| STARHUB_RABBIT_MANAGEMENT_URL | 空 | 可选，配置后用管理 API 读取未确认数；不配置时用消费者在 Redis 里的心跳推断 |

### 接口

| 接口 | 说明 |
|---|---|
| GET /api/v1/marketing/me/vouchers | 我的券：门店、门店时区、有效期、status（AVAILABLE / REDEEMED / EXPIRED），券码只给部分隐藏的 AB••••••••YZ |
| GET /api/v1/marketing/me/vouchers/{id}/code | 只有券的主人能取完整券码；已核销或已过期返回 409，别人的券返回 404 |
| GET /api/v1/merchant/me | 当前账号是哪些门店的店员；不是任何门店的店员时返回 403 |
| POST /api/v1/merchant/vouchers/preview | {shopId, code} 只读预览，券码忽略大小写、空格和连字符；其他门店的券与不存在的券都返回同一个 404 |
| POST /api/v1/merchant/vouchers/redeem | 需要 Idempotency-Key。200 返回核销记录（同键重放时 replayed=true）；409 ALREADY_REDEEMED / EXPIRED / KEY_REUSED；404 NOT_FOUND；403 不是该店店员；429 本店核销过于频繁（带 Retry-After） |
| GET /api/v1/merchant/redemptions?shopId= | 本店核销历史，券码部分隐藏，时间按门店时区显示 |
| /internal/marketing/**（网关不转发） | V0.8 新增：preflight、带原因的 resume/rebuild、reconcile、reconcile/runs、anomalies、compensations、anomalies/act、ops |

任何列表、日志、对账快照和操作日志里都没有可用的完整券码：日志只记 voucherId，幂等表只存哈希。test-v08.ps1 会在每个服务日志里搜索全部发出的券码。

### 核销事务

~~~mermaid
sequenceDiagram
  participant S as 店员页面
  participant G as 网关
  participant M as 营销服务
  participant DB as MySQL
  S->>G: POST redeem {shopId, code} + Idempotency-Key
  G->>G: 令牌桶 redeem-user / redeem-ip（429 + Retry-After）
  G->>M: 转发（去掉客户端伪造的身份头）
  M->>M: 校验会话；确认是该店店员；门店限流
  M->>DB: BEGIN
  M->>DB: INSERT IGNORE redeem_key(staff, sha256(key)) 并 SELECT … FOR UPDATE
  alt 同键、不同内容
    M-->>S: 409 KEY_REUSED
  else 同键已有结果
    M-->>S: 原结果（replayed=true）或原拒绝
  else 新键
    M->>DB: SELECT voucher … FOR UPDATE（门店、有效期、状态）
    M->>DB: UPDATE voucher SET state='REDEEMED' WHERE id=? AND state='ISSUED'
    M->>DB: INSERT voucher_redemption（voucher_id 唯一）
    M->>DB: UPDATE redeem_key 记录结果
    M->>DB: COMMIT（任一步失败整体回滚）
    M-->>S: 200（UTC 存储，按门店时区显示）
  end
~~~

防重核销有四层：店员与门店检查、幂等键行锁、带状态条件的 UPDATE、voucher_redemption 唯一键。活动结束后，只要券还在有效期内仍然可以核销。核销和过期都不会退回库存。

### 对账、补偿与安全恢复

~~~mermaid
flowchart LR
  R[Redis 名额与占位] -->|Stream relay| Q[RabbitMQ]
  Q --> W[消费者事务]
  W --> DB[(MySQL 账本)]
  DB -->|FAILED| C[补偿 PENDING]
  C -->|行锁 + Lua 去重，只退一次| R
  DB -.只读.-> REC[对账]
  R -.只读.-> REC
  Q -.只读.-> REC
  REC --> AN[异常列表]
  AN -->|可安全重试 / 暂缓 / 需人工核实| OPS[逐条处置并写操作日志]
  REC --> PF[恢复前检查]
  PF -->|全部通过| RB[rebuild：纪元 +1，仍暂停]
  RB --> PF2[恢复前检查] --> RS[resume]
~~~

- 对账只读，定时执行，也可以手动触发。报告给出总量、MySQL 剩余、已发券、已核销、过期未核销、处理中、待补偿、Redis 余量和差额拆解：差额 = 处理中 + 孤儿占位 + 待补偿 + 待核实 + 对账中 + 过期映射 + 已释放未退还 − 仅 MySQL 有的持券人。请求按 requestId 去重。RabbitMQ 队列被所有活动共享，报告会说明这些数字不能归到单个活动。
- 补偿和异常处置都按单条请求进行：先锁行，再用 Lua 去重，所以两个实例的定时任务和管理员同时点“重试”，名额也只退一次。异常分三类：可安全重试（重试用尽、待补偿、孤儿占位）、暂缓（HELD）、需人工核实（VERIFY、重建前的旧请求）。没有批量处理，也没有一键清空。
- 恢复前检查覆盖：已暂停受理、没有处理中或对账中的请求、没有待补偿、消息管道可以读取、RabbitMQ 待投递为 0、未确认为 0（读管理 API，或用消费者心跳推断）、消费者空闲、Stream 全部转发并确认。读不到任何一项统计都按“不通过”处理。检查和执行在同一把 Redis 恢复锁和同一个数据库事务里完成，执行前会再检查一次。重建会把纪元加 1；重建前的迟到消息在 MySQL 扣库存时被纪元条件挡住，转为“对账中”等待人工处理。重建后活动保持暂停，恢复受理还要通过 KEYS_PRESENT、EPOCH_MATCH 和 RECONCILED 检查，并填写原因。
- 202 之后 Redis 丢失的边界：请求已经转发到 RabbitMQ 的，MySQL 照常发券，重建时由 MySQL 恢复持有人；还没来得及转发的，只存在于 Redis，丢失后 MySQL 没有记录，也没有扣库存。学生查询这些请求得到 404，页面显示“系统恢复时这笔请求没有保留下来，没有扣名额，可以重新领取”，恢复受理后可以换新键重新领取。Redis 开启 AOF 可以缩小这个窗口，但不能消除。

### 网关限流

Redis 里的一段 Lua 对一个请求命中的所有规则同时检查：全部有余量才一起扣减，否则一个都不扣，时间取 Redis TIME。键为 starhub:rl:{gw}:<规则>:<维度值>。超限返回 429、Retry-After（秒，向上取整），以及统一的响应体 {code:429, message, data:{reason:RATE_LIMITED, rule, retryAfterMs}, requestId}。用户维度取令牌里的 sid，并到 Core 的会话表核对；无效、伪造或已退出的令牌退回按 IP 计。

| 规则 | 接口 | 维度 | 容量 / 每秒补充 |
|---|---|---|---|
| claim-user | POST 领取 | 用户 | 5 / 1 |
| claim-ip | POST 领取 | IP | 60 / 30 |
| claim-campaign | POST 领取 | 活动 | 400 / 300 |
| poll-user | GET 领取结果 | 用户 | 20 / 5 |
| redeem-user | POST 核销预览与确认 | 店员 | 10 / 5 |
| redeem-ip | POST 核销预览与确认 | IP | 30 / 15 |
| （营销服务内）门店 | POST 核销确认 | 门店 | 30 / 秒窗口 |

前端收到 429 后，按 Retry-After 加随机抖动等待，再用同一个 Idempotency-Key 自动重试（领取最多 3 次，核销会一直等到可以重试），所以不会重复领取或重复核销。限流只拦请求，正确性不依赖限流。

### 若依后台

“星集管理 → 对账与异常”（菜单 9007，权限 starhub:reconcile:list）提供以下功能：

- 立即对账、历史快照、差额拆解。
- 异常请求列表，带处置建议。
- 补偿记录按状态查询。
- 操作日志，可按 requestId 筛选。

逐条处置需要权限 starhub:reconcile:handle（菜单 9008），每次都要填 2 到 200 字的原因。处置动作有四种：

- 重试：按原 requestId 重新执行。
- 核实后退还：服务端会再核对一次，如果退还会让 Redis 超卖就拒绝。
- 关闭：不退还名额。
- 暂缓。

“限量活动”页的恢复受理和安全恢复会先显示服务端的检查清单，全部通过并填写原因后才能执行。若依操作日志和营销库 ops_action 都会记下操作人、原因、处理前后状态和 traceId。

### HS256 密钥评估

本版不迁移到非对称签名。迁移要同时改 Core 的登录、刷新轮换、设备列表和退出，以及网关和营销服务的验签，还要设计新旧令牌的过渡期，超出本版范围，强行改动会危及已稳定的登录链路。V0.8 的缓解措施：

- 网关只把令牌里的 sid 当作限流线索，必须到 Core 会话表核对后才计入用户维度。
- 营销服务继续每次核对设备会话。
- 核销权限只来自 shop_member。

风险不变：持有 STARHUB_JWT_KEY 的服务可以签发令牌。V0.9 计划见 docs/07-v08-report.md。

### 验收

~~~powershell
mvn -B -ntp -f server/pom.xml verify       # 全部模块；营销与网关测试会启动临时 redis-server（需在 PATH 中），从不连 16379
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v08.ps1                       # 隔离验收全部
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v08.ps1 -SkipLoad -SkipFaults # 只跑功能与浏览器
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v08.ps1 -ServerRoot <打包副本>\server
$env:STARHUB_UI_STUB='1'; npm --prefix apps/web test -- tests/merchant.spec.ts          # 不需要后端的页面用例（需先启动 5173）
~~~

test-v08.ps1 只创建并清理自己的资源：

- 临时库 shv08xxxx、shv08xxxxm（营销库账号只有 SELECT/INSERT/UPDATE 权限），以及升级比对用的 shv08xxxxu、shv08xxxxf。
- 无持久化的 Redis 16383。
- RabbitMQ 虚拟主机 shv08xxxx。
- Nacos 分组 shv08xxxx。
- 端口 8083、8115、8134、8135、5181。

“MQ 中断”的做法是清除本虚拟主机的权限并关闭它的连接，属于连接中断，共享的 RabbitMQ 进程不会停。报告写入 .local/v08-claim-load-limited.json、v08-claim-load-unlimited.json 和 v08-redeem-load.json。

### 架构

~~~mermaid
flowchart LR
  WEB[学生端 / 店员页 Vue] --> GW[网关 8080<br/>限流 + 去伪造身份头]
  ADMIN[若依 8200] -->|内部密钥 + 操作人| MKT
  GW --> CORE[Core 8100]
  GW --> MKT[营销 8130 ×N]
  GW -.令牌桶.-> RL[(Redis)]
  MKT --> MR[(Redis 名额/Stream)]
  MKT --> MQ[[RabbitMQ]]
  MQ --> MKT
  MKT --> MDB[(starhub_marketing)]
  CORE --> CDB[(starhub_demo)]
~~~

### 5 分钟演示

1. （0:00）student1 登录 → 限量领券 → 领取，页面显示“已受理，正在发券”，随后显示到账，券码部分隐藏。
2. （0:40）我的优惠券：状态标签、门店时间有效期，点“出示核销码”全屏显示 4-4-4 分组的券码。
3. （1:20）退出，student3 登录 → 门店核销 → 输入券码 → 查询显示“可核销” → 确认核销 → 核销成功，最近核销里出现部分隐藏的码。再确认一次会显示“该券已核销”。
4. （2:10）student2（松林书屋）输入同一个码，显示“券码无效或不属于本店”；student1 直接打开 #merchant，显示“没有核销权限”。
5. （2:40）若依 → 对账与异常 → 立即对账：一致，展示差额拆解和“队列被所有活动共享”的说明。
6. （3:20）限量活动 → 暂停 → 安全恢复：检查清单全部通过，填写原因后执行，纪元 +1 且仍暂停；再做恢复受理的检查 → 恢复。操作日志中出现两条记录。
7. （4:20）展示 .local/v08-claim-load-*.json：限流开和关两种情况下的吞吐、P95、429 数量、系统错误 0、发券 100 张、无超卖。

### V0.8 发布说明（建议标签 v0.8.0-demo，由 Codex 创建）

- 新增：门店核销（店员身份、预览、确认、历史）；学生券的状态、部分隐藏的券码和出示核销码；网关多维度限流；对账、异常处置、带原因的恢复和操作日志；若依对账页。
- 变更：领取结果和券列表不再返回完整券码；resume / rebuild 必须带原因；网关依赖 Redis；券码生成改用 SecureRandom。
- 修复：V0.7 安全恢复的检查漏洞（未确认消息、Stream 未投递和待处理、处理中请求、待补偿、统计不可用、检查和执行之间的竞争、迟到的旧消息、重建后保持暂停）。
- 已知限制：HS256 对称密钥；未开启 AOF 时 Redis 丢失窗口；限流按 IP 时依赖可信代理配置。

## V0.7 校园商家限量抢券

学生在活动中心看到本校商家的限量券，开抢后点击领取。服务端在 Redis 里用一段 Lua 原子完成资格、库存和去重判断，受理即返回 202，再经 Redis Stream → RabbitMQ → 消费者异步写 MySQL 发券。202 只表示“已受理、正在发券”，页面轮询到 SUCCEEDED 才显示到账。本阶段不做支付、核销、IM 和完整对账，网关级限流留到 V0.8（均已在 V0.8 完成，见上文）。

### 启动、停止与迁移

~~~powershell
pwsh -NoProfile -File infra/native-start.ps1   # RabbitMQ（领券必需）
./infra/start.ps1 -Build                       # 静态地址
./infra/start.ps1 -Build -Nacos                # Nacos 注册发现
./infra/admin-start.ps1                        # 若依；自动执行 infra/admin-v07.sql 菜单
./infra/stop.ps1
~~~

- 迁移：infra/db.ps1（start.ps1 调用）执行 infra/marketing.sql，建独立库 starhub_marketing 和账号 starhub_mkt（仅 SELECT、INSERT、UPDATE，不能访问 Core 的表），密码生成在 .local/marketing-db.key。脚本可重复执行。若依菜单 9004～9006 由 infra/admin-v07.sql 写入（限量活动、编辑、预热/暂停/恢复三个权限码），把菜单分配给需要的角色即可。
- 未检测到本次 native-start 启动的 RabbitMQ 时，营销服务以 STARHUB_MARKETING_ASYNC=false 启动，活动可浏览但领取返回 503，不会把请求堆在 Redis 里。
- 营销服务通过 Core 已有的 GET /api/v1/me（OpenFeign，静态地址或 Nacos + LoadBalancer）取学生校区，按用户缓存 5 分钟，不跨库读 Core 表。

| 配置 | 默认 | 说明 |
|---|---|---|
| MKT_DB_URL / MKT_DB_USER / MKT_DB_PASSWORD | starhub_marketing / starhub_mkt / 空 | 营销独立库与账号，db.ps1 设置 |
| CORE_URL（starhub.core.url） | http://127.0.0.1:8100 | Nacos 配置下为空，走 lb |
| STARHUB_MARKETING_ASYNC | true | false 时领取返回 503 |
| STARHUB_INTERNAL_KEY | 无 | 若依调用 /internal/marketing/** 的共享密钥，短于 32 位时内部接口全部关闭 |
| STARHUB_MARKETING_URL（若依） | http://127.0.0.1:8130 | 若依后端转发地址，浏览器从不接触内部密钥 |
| starhub.marketing.relay.claim-idle-ms | 15000 | 其他实例接管未确认 Stream 消息的空闲时间 |
| starhub.marketing.fault.halt-after-publish / halt-after-commit | 0 | 仅隔离验收使用的故障注入，0 关闭 |

### 接口

| 接口 | 说明 |
|---|---|
| GET /api/v1/marketing/campaigns | 本校已预热的活动、剩余、阶段（UPCOMING/LIVE/SOLD_OUT/PAUSED/ENDED）、我的领取状态、serverTime |
| GET /api/v1/marketing/campaigns/{id} | 详情；他校或草稿 404 |
| POST /api/v1/marketing/campaigns/{id}/claims | 需要 Idempotency-Key（8～128 位可见 ASCII）与 X-StarHub-Client: web。202 已受理；同键重试返回原结果（200 终态 / 202 处理中）；409 NOT_STARTED、ENDED、SOLD_OUT、ALREADY_CLAIMED（附原领取）、KEY_REUSED；404 他校；503 UNAVAILABLE |
| GET /api/v1/marketing/claims/{requestId} | 只有本人可查：PROCESSING、SUCCEEDED（附券码）、FAILED、RECONCILING |
| GET /api/v1/marketing/me/vouchers | 我的优惠券 |
| /internal/marketing/**（网关不转发） | 若依专用：shops、campaigns 增改、warmup、pause、resume、rebuild、diagnostics，需 X-Internal-Key 与 X-Operator-Id |

学生端入口在首页“限量领券”（#coupons、#coupons/{id}、#vouchers）。倒计时按服务端时间校准；按钮受理期间禁用；Idempotency-Key 存在 sessionStorage，超时或断网后用同一个键重试；轮询间隔 1、2、4、4… 秒，最多 8 次后改为“继续查询”，离开页面即停止。

### 数据与 Redis 键

- MySQL（starhub_marketing，UTC）：shop、campaign（DRAFT→READY→LIVE→ENDED，remaining 与 CHECK 约束）、claim_request（request_id 唯一）、voucher（request_id 唯一、(campaign_id,user_id) 唯一、code 唯一）、campaign_event（(request_id,type) 唯一，审计）、claim_compensation（库存退回待办）。
- Redis（同一活动的键共享 hash tag，可进 Redis Cluster 同槽）：

| 键 | 类型 | 内容 |
|---|---|---|
| starhub:mkt:{id}:meta | hash | 校区、起止毫秒、总量、paused（0 或原因）、warmed |
| starhub:mkt:{id}:stock | string | 剩余可受理数 |
| starhub:mkt:{id}:users | hash | userId → requestId（每人一个名额） |
| starhub:mkt:{id}:reqs | hash | requestId → 状态\|userId\|受理毫秒 |
| starhub:mkt:{id}:idem | hash | userId:Idempotency-Key → requestId |
| starhub:mkt:{id}:stream | stream | 受理事件，消费组 relay |
| starhub:mkt:{id}:returned | hash | 已退回库存的请求（补偿只做一次） |
| starhub:mkt:idem:{u用户}:摘要 | string | 幂等键归属的活动，8 天，防止同一键跨活动复用 |

活动相关键在活动结束 + 7 天后过期。时间判断用 Redis TIME，不信任各实例时钟。

### 一致性设计

~~~mermaid
sequenceDiagram
    autonumber
    participant S as 学生页
    participant G as Gateway
    participant M as 营销实例
    participant R as Redis
    participant Q as RabbitMQ
    participant D as MySQL
    S->>G: POST claims + Idempotency-Key
    G->>M: 转发（移除身份头）
    M->>R: claim.lua：资格、时间、库存、去重；XADD 后 DECR 并登记
    R-->>M: ACCEPTED requestId
    M-->>S: 202 已受理（不是成功）
    loop StreamRelay 每 100 ms
        M->>R: XREADGROUP relay（先读自己的 pending，再接管空闲超时的）
        M->>Q: 持久化消息 + mandatory + publisher confirm
        Q-->>M: confirm
        M->>R: XACK（确认后才 ACK；未 ACK 的会被重发）
    end
    Q->>M: ClaimWorker 拉取
    M->>D: 事务：INSERT IGNORE 请求行 → 锁行 → UPDATE remaining>0 → INSERT voucher → SUCCEEDED
    D-->>M: COMMIT
    M->>Q: MQ ACK（提交后才 ACK；重复投递按 request_id 复用原结果）
    S->>G: GET claims/{requestId}（1、2、4 s 退避）
    G->>M: 先查 MySQL，再查 Redis
    M-->>S: SUCCEEDED + 券码
~~~

- Lua 原子性：一段脚本内完成类型校验、同键复用、每人一次、暂停、校区、Redis TIME 时间窗、库存判断，所有拒绝都不写任何键；第一次写操作是 XADD，若 XADD 失败（如键类型被破坏）脚本中止且库存不变，因此“扣了库存却没有事件”不会发生。
- Stream → RabbitMQ：至少一次。发布等 confirm 后才 XACK；进程在两者之间死亡时，消息留在 pending，本实例重启先补发自己的 pending，其他实例在 claim-idle-ms 后用 XCLAIM 接管。重复消息由消费端去重。
- 消费端：数据库唯一约束 + 行锁 + UPDATE remaining>0 三重兜底，防止重复与超卖；提交后才 ACK，提交成功而 ACK 丢失时重投会得到 REUSED。数据库判定失败（他校、时间窗外、已持有、库存不足）时 FAILED，并写 claim_compensation，由 Compensator 用一次性 Lua 退回 Redis 名额；与预期不符的（MySQL 已无库存但 Redis 受理）进入 VERIFY 人工复核，诊断会显示。短暂数据库错误在进程内重试 3 次，累计 8 次仍失败标记 RECONCILING。格式错误或伪造的消息进入 starhub.marketing.claims.invalid。
- Redis 丢键：领取发现 meta 或 stock 缺失时返回 503 并暂停活动，不会重建一个“满库存”的计数器；重复预热也拒绝。管理员在若依“诊断”里看到问题和步骤：保持暂停 → 等待队列和 Stream 清空 → “安全恢复”从 MySQL 的 remaining 与 voucher 持有人重建键（仍保持暂停）→ 核对后“恢复受理”。
- 已知边界：Redis 未开启持久化时，若在 XADD 之后、转发到 RabbitMQ 之前整个 Redis 丢失，这些已返回 202 的请求会丢失，学生查询看到 404/RECONCILING，需要人工处理；生产应开启 AOF（appendfsync everysec 仍有约 1 秒窗口）或使用主从 + 持久化。

### 若依后台

“星集管理 → 限量活动”：新建/编辑草稿（时间以本地时间选择、按 UTC 保存）、预热（并发预热只生效一次）、暂停、恢复受理、安全恢复、诊断。权限码 starhub:campaign:list / edit / warmup，操作写入若依操作日志，营销库 campaign_event 另记操作人。浏览器只访问若依，若依后端带内部密钥和当前操作人 ID 调营销服务。

### JWT 共享密钥边界

营销服务与 Core 共用 HS256 对称密钥 STARHUB_JWT_KEY 校验学生令牌，并检查 Redis 中的设备会话。对称密钥意味着任何持有它的服务都能签发令牌；V0.7 营销服务承担领券这种有价值的写操作，风险随之上升。建议 V0.8 迁移：Core 改用 RS256/ES256 私钥签名并公开 JWKS，网关和其他服务只持公钥；迁移期 Core 同时接受旧 HS256 令牌一个令牌有效期（含刷新）后下线旧密钥，并为 kid 预留轮换。

### 回归与验收

~~~powershell
mvn -B -ntp -f server/pom.xml test        # 含营销 20 个用例：真实 redis-server 上 1000 人×4 次抢 100、H2(MySQL 模式) 上 150 条消息发 100 张
npm --prefix apps/web test                 # 演示栈上的浏览器用例，含 tests/coupons.spec.ts
$env:STARHUB_WRITE_TEST='1'; npm --prefix apps/web test -- tests/coupons.spec.ts   # 会在演示库写活动和领取记录
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1             # 隔离验收全部
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1 -SkipLoad -SkipFaults
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1 -Users 1000 -Stock 100 -Concurrency 200 -ServerRoot <打包副本>\server
~~~

test-v07.ps1 只创建并在结束时清理自己的资源：Core 临时库与账号 shv07xxxx、营销临时库与最小权限账号 shv07xxxxm、无持久化 Redis 16382、RabbitMQ 虚拟主机 shv07xxxx，端口 8082、8114、8132、8133 必须空闲；不碰演示库、starhub_marketing、Redis 16379、Elasticsearch 和 OSS。服务运行中 JAR 被占用时，可把 server 复制出去打包后用 -ServerRoot 指向副本。

- tests/v07/claim-check.mjs functional：校验与草稿编辑、两个实例 12 路并发预热、预热后禁止编辑、未登录/伪造身份头/他校/缺少客户端头/退出登录、同一学生 10 路同键和 10 路换键、键跨活动复用、结果仅本人可见与重新登录后找回、未开始/开始/已结束边界与状态推进、售罄、删除 stock 键后的 503 → 暂停 → 诊断 → 拒绝盲目预热 → 安全恢复 → 恢复受理。
- tests/v07/claim-load.mjs：1000 个真实学生账号经网关正常登录，每人首次 + 同键重试 + 两次换键，共 4000 个请求打乱后以 200 并发经网关发出，统计响应分类、售罄与系统错误分开、错误率、吞吐、P50/P95/P99、异步收敛时间，断言券 100、持有人 100、MySQL 剩余 0、Redis 库存 0、无重复、无超卖、无未决、Stream pending 0、队列积压 0，报告写入 .local/v07-load.json。
- 故障：暂停消费者积压后恢复；转发在发布后、XACK 前崩溃，由另一实例接管；消费者在提交后、ACK 前崩溃，重启后重投复用。每项都断言收敛后的账本。
- 失败时非零退出，日志保留在 .local/v07-*.log，诊断写入 .local/v07-diagnostics.txt。

## V0.6 搜索、详情缓存与营销服务

启动方式不变。新增的营销服务随应用一起启动、停止，日志在 .local/marketing.log，PID 记录在 .local/marketing.pid。

~~~powershell
pwsh -NoProfile -File infra/native-start.ps1
./infra/start.ps1 -Build              # 静态地址
./infra/start.ps1 -Build -Nacos -Replica   # Nacos + 双搜索实例
~~~

| 进程 | 端口 | 说明 |
|---|---|---|
| starhub-marketing | 8130 | 独立 Spring Boot 进程，server/marketing 模块，不依赖 Core 的实体和 Mapper |
| Gateway 路由 | 8080 | /api/v1/marketing/** 优先（order -1）转发营销服务，其余 /api/v1/** 仍到 Core。两条路由都会移除 X-User-Id、X-Demo-User、X-Operator-Id、X-Internal-Key |

Nacos 模式下 Gateway 使用 lb://starhub-marketing，营销服务注册在 STARHUB 分组。test-nacos.ps1 额外检查营销实例端口和经网关的受保护接口。

### 搜索

- 学生端市集整页改为服务端查询：关键词、分类、价格区间（分）、最新、相关度、价格升降序，每页 20 件，滚动或点击「加载更多」增量加载。返回详情后保留已加载列表和滚动位置。收藏页按收藏 ID 读取详情（最多 60 件），不可见的收藏会被隐藏并提示数量。
- 校区始终取自登录用户。ES 强制过滤校区与 ON_SALE；Core 对每页命中一次批量 SQL 复核（校区、在售、分类、价格），按 ES 顺序返回。被复核淘汰的商品由后续页补齐（最多 3 轮），游标始终停在 ES 最后一条命中之后，不会漏页。
- 排序键：最新 publishedAt↓ id↓；相关度 _score↓ publishedAt↓ id↓；价格 priceCent + id 同向。关键词为空时相关度按最新处理。
- 关键词过滤是标题或描述的不区分大小写子串匹配（ES wildcard ↔ MySQL LOCATE），保证与 SQL 等价；相关度用 cjk 分析器（中文二元切分）的 match_phrase / match 打分。前端提交的只有结构化参数，ES 查询全部由搜索服务生成。
- 翻页使用 PIT + search_after，PIT keep_alive 5 分钟，每页续期并使用 ES 返回的最新 PIT ID；最后一页立即关闭 PIT，筛选条件变化时页面调用 /search/release 提前释放。游标由 Core 用内部密钥派生的 HMAC 签名，绑定校区、查询摘要、排序与有效期，任意 Core / 搜索实例都可继续。篡改、跨校、条件变化返回 400；过期或 PIT 已失效返回 410「搜索结果已过期，请重新搜索」。别名切换后旧 PIT 继续读旧索引（重建保留旧索引），新搜索读新索引。
- 搜索不可用时降级为 MySQL keyset 查询（published_at, id），每页最多 50 件，degraded=true，仅支持最新排序。带着 ES 游标降级时返回 reset=true 并从第一页重新开始；MySQL 游标一直留在 MySQL，不与 ES 混排。
- 高亮在 Core 按同一子串规则计算，返回 `{text, hit}` 片段和 titleHit / descriptionHit，Vue 只用文本插值，数据里的 `<b>` 等标记按原文显示。联想按校区和在售过滤，最多 8 条去重标题，输入 200 ms 防抖，新请求取消旧请求，迟到响应按序号丢弃。
- V0.6 默认使用独立别名 starhub-listings-v06，首次启动时仅在别名不存在时建索引，保留原 starhub-listings。若显式配置 STARHUB_INDEX 指向旧映射，主实例会等待手动执行 ./infra/rebuild-search.ps1，再开始消费。升级前请先确认两个实例的目标别名一致。starhub.search.limit 仍由 Nacos 动态控制，现在是每页上限。

~~~http
GET /api/v1/search/listings?q=耳机&categoryId=1&minPriceCent=1000&maxPriceCent=50000&sort=relevance&size=20
GET /api/v1/search/listings?q=耳机&categoryId=1&minPriceCent=1000&maxPriceCent=50000&sort=relevance&size=20&cursor=<nextCursor>
GET /api/v1/search/suggest?q=耳
POST /api/v1/search/release        {"cursor":"<nextCursor>"}
~~~

~~~json
{"code":200,"data":{"items":[{"id":"101","title":"银色头戴式降噪耳机","priceCent":28900,"…":"…",
  "highlight":{"title":[{"text":"银色头戴式降噪","hit":false},{"text":"耳机","hit":true}],
  "description":[…],"titleHit":true,"descriptionHit":false}}],
  "degraded":false,"nextCursor":"eyJraW5kIjoi…","reset":false,"sort":"relevance","total":1}}
~~~

旧调用 GET /api/v1/search/listings?q=耳机 仍然有效，商品字段保持在 items 顶层；空关键词现在表示浏览全部。搜索服务旧的 GET /internal/search 保留。

### 商品详情缓存

- GET /api/v1/listings/{id} 只缓存公开详情，键为 starhub:v2:listing:{id}:d:{校区}，值 TTL 随机 60～90 秒，「不可见」缓存 5 秒。用户校区每次实时查询，认证、订单、预约资格仍走原有实时校验。
- 所有商品变更都经过 OutboxWriter.listing：事务提交后删除缓存并递增该商品的代次。读者在查库前记下代次，只有代次未变才允许回填，所以并发的旧值或「不可见」不会在提交后写回。同一事件还进入独立队列 starhub.listing-cache（与 starhub.search 分开），消费者重复删除，Redis 失败不确认、由 RabbitMQ 重投。删除是幂等的，重复和乱序事件无副作用。
- 热点：同一 JVM 内同键合并为一次查库；跨实例用带令牌的 3 秒锁，只有持有者能解锁。等待者最多约 600 ms，之后直接查库且不回填。Redis 出错时直接查库并在 5 秒内绕过缓存，校区隔离不受影响。
- STARHUB_LISTING_CACHE=false 或 --starhub.listing-cache.enabled=false 关闭缓存（用于基线对比）。
- 计数：GET http://127.0.0.1:8100/internal/metrics（Header X-Internal-Key，值见 .local/internal.key），返回 cache.hits / nullHits / misses / loads / coalesced / fillRejected / errors 等，以及 MyBatis 实际发出的语句数（StudentMapper.find 为登录，ListingMapper.campusOf 为校区校验，ListingMapper.findOne 为详情）。POST /internal/metrics/reset 清零。只监听 127.0.0.1，网关不转发 /internal。

### 营销服务边界

- 公开：GET /api/v1/marketing/health，只返回 `{"service":"starhub-marketing","status":"UP"}`。
- 受保护：其余 /api/v1/marketing/**。营销服务自行校验 Core 签发的访问令牌（HS256、签发者、受众、有效期）并确认 Redis 中的设备会话仍存在，退出或移除设备后立即失效。身份只来自令牌，伪造的身份头无效；写请求同样要求 X-StarHub-Client: web。目前只有 GET /api/v1/marketing/campaigns 占位（返回空列表与当前用户 ID）。
- 取舍：营销服务与 Core 共享 JWT 对称密钥，因此理论上可以签发令牌。第 7 阶段若营销服务承载更多逻辑，建议改为 Core 用非对称密钥签名、其他服务只持公钥。营销数据将来使用独立库和账号，本阶段不建表。

### 隔离验收与压测

在原生依赖已启动（native-start.ps1）、项目已构建的情况下运行。脚本创建临时库 shv06xxxx 与同名账号、Redis 16381、RabbitMQ 虚拟主机、以库名为前缀的 ES 索引和别名，启动两个搜索实例（8123 主、8124 副本）、三个 Core（8111、8112、8113：搜索不可达且关闭缓存）、营销 8131 和网关 8081，结束时只清理这些资源。存储强制为本地，不写 OSS。端口 8081、8111～8113、8123、8124、8131、16381 必须空闲。

~~~powershell
pwsh -NoProfile -File infra/test-v06.ps1                       # 全部
pwsh -NoProfile -File infra/test-v06.ps1 -SkipLoad -SkipUi     # 只跑接口验收
pwsh -NoProfile -File infra/test-v06.ps1 -Concurrency 64 -Requests 5000 -Repeats 3
~~~

- 数据：tests/v06/fixture.mjs 用固定种子（默认 20261213）生成 10000 件商品，覆盖三个校区、六种状态、大量同一时间和同一价格的商品，以及特殊字符、XSS 文本和若干固定编号样本。
- tests/v06/search-check.mjs：17 组条件 × 两个校区与 SQL 逐条对比完整翻页顺序，另有每页 7 件的价格排序全量翻页；相关度与 _analyze 分词；A→B→A 实例切换；游标篡改、跨校、条件变化、过期、PIT 释放与最后一页；翻页中审核上架、下架、改价和索引别名切换；搜索不可用降级与 MySQL keyset；高亮、联想、特殊字符与参数边界；200 并发冷启动击穿、不可见缓存、改价/下架/预约/取消/超时释放/成交后的失效、独立缓存队列、缓存故障回退；营销路由、伪造身份头和退出登录。
- tests/v06/load.mjs：同一数据、同一请求序列，分别压 Core A（缓存开）和 Core C（缓存关），记录并发、请求数、错误率、吞吐、P50/P95/P99，以及登录、校区校验、详情 SQL 次数和缓存命中，原始数据写入 .local/v06-load.json。
- apps/web/v06-ui-check.mjs：学生端 5173 已启动时，在 Edge 中把 API 转到测试 Core，检查总数、加载更多、详情返回、XSS 文本、联想、价格筛选与排序、过期提示、390 宽度、移除另一台设备和降级提示，截图为 .local/v06-desktop.png、.local/v06-mobile.png。
- 演示栈上的浏览器用例新增 apps/web/tests/search.spec.ts，随 npm --prefix apps/web test 运行。V0.5.1 回归继续使用 test-orders.ps1（-Async 与同步两种）和 test-nacos.ps1。

### 已知限制

- 子串过滤对 ASCII 不区分大小写；MySQL 的 utf8mb4_0900_ai_ci 还忽略重音和全半角，ES 不忽略，含这类字符时两边可能不同。
- 大字段 wildcard 查询在单机 1 万量级可用，数据量继续增大时应改为 n-gram 字段。
- 相关度只作排序信号，不影响结果集合。
- 只开启 outbox 投递时才有独立缓存队列；未启动 RabbitMQ 时只靠提交后删除和最长 90 秒的 TTL。
- 重建索引仍只由主搜索实例执行，旧索引保留以便 PIT 继续读取，需要人工清理。

## V0.5.1 注册发现、动态配置与双实例

在 PowerShell 7.4 或更高版本从仓库根目录执行。若已有应用在运行，先执行 ./infra/stop.ps1。若依管理端仍经网关固定转发至 8200。

~~~powershell
pwsh -NoProfile -File infra/native-start.ps1
./infra/start.ps1 -Build -Nacos -Replica
~~~

已有当前版本的 JAR 可省略 -Build。仅需一个搜索实例时省略 -Replica。省略 -Nacos 和 -Replica 则使用静态地址，支持 CORE_URI、STARHUB_SEARCH_URL 覆盖。两种模式均使用 OpenFeign 查询，查询失败由 Core 降级至 MySQL。切换启动模式需要重启应用。./infra/stop.ps1 同时停止本项目启动的 Nacos，-StudentOnly 保留 Nacos、若依、MySQL 和 Redis。消息与 ES 依赖仍用 infra/native-stop.ps1 单独停止。

- 本地单机 Nacos 3.3.1 安装在 .local/registry/nacos，使用内嵌数据库。首次启动下载并校验发行包。控制台在 [8858](http://127.0.0.1:8858/)，账号 nacos，密码由脚本生成，用 (Get-Content .local/nacos.key -Raw).Trim() | Set-Clipboard 复制。服务端 HTTP 8848，gRPC 9848、9849，其他内部通信 7848，均绑定回环。演示客户端共用本机管理员身份，生产部署需单独分配最小权限账户。
- 控制台选择 public 命名空间，分组 STARHUB。服务列表包含 starhub-gateway (8080)、starhub-core (8100)、starhub-search (8120 和可选 8122)。Gateway 用 lb://starhub-core 转发学生 API，Core 通过 OpenFeign 和 Spring Cloud LoadBalancer 按服务名轮询 Search。Search 的内部接口继续要求内部密钥，不向网关公开。
- 8120 负责索引维护和查询，8122 只查询同一 ES 别名。主实例停止后副本可继续查已有索引，但不接管消息消费与重建。Nacos 本身是单节点。
- 配置列表中 starhub-search.properties 的 starhub.search.limit 控制 ES 单次返回上限，范围 1～100，初始 100。两实例监听同一个配置，发布后无需重启。infra/nacos-config.ps1 -Limit 10 会覆盖此演示配置文件，仅用于单项配置。MySQL 降级查询仍限制为 100 件。
- 完整模式启动后执行 pwsh -NoProfile -File infra/test-nacos.ps1。脚本用 student1 登录，临时改变搜索上限，使用 Nacos 管理接口下线再上线副本，检查两端日志和实际请求，最后恢复原配置并退出测试会话。测试期间避免其他搜索流量。日志在 .local/search.log 和 .local/replica.log。

## V0.5 消息投递、搜索与交易通知

Windows 本机完整模式先启动依赖，再启动应用。第一次运行 native-start.ps1 下载 Erlang/OTP 27.3、RabbitMQ 4.0.7 和 Elasticsearch 8.17.3 到 .local，按固定 SHA-256 校验。需要约 665 MB 下载流量和数 GB 可用空间。仅供本机演示，ES 关闭认证，RabbitMQ 使用回环连接，勿对公网开放。

~~~powershell
pwsh -NoProfile -File infra/native-start.ps1
./infra/start.ps1 -Build
~~~

已有新版本 JAR 时省略 -Build。停止应用用 ./infra/stop.ps1，再用 pwsh -NoProfile -File infra/native-stop.ps1 停止本机消息和搜索依赖。若省略依赖启动步骤且未显式启用投递，Core 保留待发事件，关键词查询自动使用 MySQL。启动脚本检测本项目的 broker.pid 和进程启动时间，识别本机模式。依赖恢复后重启应用即可启用异步功能。

也可以使用 infra/compose.yaml 代替原生依赖，两个模式不能同时占用 5673、9201。先在当前 PowerShell 设置 SPRING_RABBITMQ_PASSWORD 环境变量，首次启动后使用同一密码。设置 $env:SPRING_RABBITMQ_USERNAME='starhub' 和 $env:STARHUB_OUTBOX_ENABLED='true'，执行 docker compose -f infra/compose.yaml up -d，待两个服务就绪后运行应用启动脚本。停止依赖使用 docker compose -f infra/compose.yaml down。Compose 方案尚未在本机验证。

### 体验与排查

- （以下为 V0.5 行为，V0.6 已改为服务端筛选和游标翻页，见上文。）学生端输入关键词后等待 250 毫秒触发搜索。GET /api/v1/search/listings?q=耳机 由 Core 按当前用户校区发往 8120 搜索服务，再从 MySQL 复核商品可见性。关键词最多 100 字符，按发布时间倒序取最近 100 件，分类和价格排序仅作用于这些结果。搜索失败时返回 degraded=true，并在页面提示使用 MySQL 基础搜索。联想复用当前结果的前五个标题。
- 卖家在「我的发布」对在售商品改价或下架。下架转为草稿，重新提交需要审核。两种操作都检查卖家、校区、商品状态和版本。下单后，在「我的订单」展开「最近交易通知」可查看本人最近 20 条状态变更，点击进入详情。
- 商品和订单写入与 Outbox 共用本地事务。Core 通过 30 秒租约领取事件，按 mandatory 和发布确认结果标记 SENT。失败退避重试，默认第 8 次失败后标记 DEAD 并记录日志。检查 outbox 的 attempts、last_error、next_retry_at 和 .local/core.log。排除故障后可按具体 event_id 将 DEAD 行改回 PENDING，重置 attempts 为 0、next_retry_at 为 NULL。
- RabbitMQ 的 starhub.events 直连交换机将 ListingChanged 路由到 starhub.search，将 OrderChanged 路由到 starhub.orders。消费者在落库或索引成功后确认，重复订单通知受 (user_id,event_id) 唯一键保护。格式错误的事件转入对应的 .invalid 队列。ES 按商品版本执行外部版本比较，非在售状态保留不可见记录，旧事件无法覆盖新状态。
- 搜索服务启动时复用已有别名，首次运行从 MySQL 全量导入。重建失败时同一进程复用暂存索引。手动执行 ./infra/rebuild-search.ps1 可重建索引。单个搜索实例暂停消费、分批读取、校验总数、原子切换 starhub-listings 别名，然后继续处理积压事件。旧索引保留，需关注磁盘占用。此方案适用于单实例演示，未实现多实例重建协调、PIT 游标或自动清理旧索引。

### 隔离验收

在原生完整模式和学生端启动后执行以下命令。第一条使用独立 RabbitMQ 虚拟主机、临时 ES 索引和搜索服务 8121，验证商品提审上架、改价、下架、事件重放、索引重建、交易通知和跨校隔离。第二条不启动测试搜索服务，验证 MySQL 降级。两者共用测试端口，请依次运行。图片记录在临时库中构造，不写 OSS。

~~~powershell
pwsh -NoProfile -File infra/test-orders.ps1 -Async
pwsh -NoProfile -File infra/test-orders.ps1
~~~


## 本地测试账号

| 页面 | 账号 | 用途 | 密码文件 |
|---|---|---|---|
| [学生端](http://127.0.0.1:5173/) | student1 | 湖畔校区买家 | .local/student1.key |
| 学生端 | student2 | 松林校区，验证跨校隔离 | .local/student2.key |
| 学生端 | student3 | 湖畔校区卖家 | .local/student3.key |
| [管理端](http://127.0.0.1:5174/login) | admin | 星集管理 → 商品审核、校区范围 | .local/admin.key |
| 管理端 | observer | 观察员，无校区范围权限 | .local/observer.key |

密码只在初始化时随机生成。打开对应文件复制，或使用以下命令复制到本机剪贴板。管理端自行修改密码后文件不会同步更新。

~~~powershell
(Get-Content .local/student1.key -Raw).Trim() | Set-Clipboard
~~~

## 验收

1. 用 student1 登录，查看商品 101。新开隐私窗口登录同一账号。点击右上角账号图标打开登录设备，移除另一窗口的会话。另一窗口再次请求数据时会要求重新登录。
2. 从当前设备退出，改用 student2 和松林校区登录。访问 /#101 应提示不可见。商品 109 和 110 分别为待审和已售，任何学生都不能查看。
3. 用 admin 打开校区范围，核对两条记录。换 observer 确认菜单不可见，直接请求也被拒绝。
4. 在两个端都已启动的情况下运行下列命令。浏览器用例使用 Microsoft Edge，依赖默认样本及初始密码。

~~~powershell
npm --prefix apps/web run build
npm --prefix apps/admin-web run build:prod
npm --prefix apps/web test
~~~

## V0.4 预约与面交

1. 在两个独立浏览器窗口（普通与隐私窗口）分别登录湖畔校区的 student1 和 student3。启动时 infra/v04.sql 升级订单表，infra/trade-demo.sql 将 101～108 中无卖家的在售样品分给 student3。
2. student1 打开[商品详情](http://127.0.0.1:5173/#101)，点击「立即预约」并确认。[我买到的](http://127.0.0.1:5173/#orders/buyer)中会出现订单。预约保留 15 分钟，交接前任一方可取消。到期后定时任务约每 30 秒扫描一次，释放尚未交接的商品。
3. student3 打开[我卖出的](http://127.0.0.1:5173/#orders/seller)，进入订单，完成面交后点击「确认交接」。student1 刷新订单并「确认收货」。完成后商品永久售出。为保留默认回归样本，完整成交演示建议使用自己发布并审核通过的商品。
4. 交接后 24 小时未确认会标记为 MANUAL_REVIEW，继续占用商品。当前尚无人工处置页面。订单快照、状态日志和 outbox 待发送事件保存在 MySQL，V0.5 可启用 RabbitMQ 投递。

在项目启动后从仓库根目录运行隔离验收。脚本使用独立 Core 8110、Redis 16380 和临时 MySQL 库，结束后自动清理。浏览器请求由 Playwright 转到测试 Core，使用本地存储。测试包含 50 人同时预约、同键重试、越权、两种超时、双端成交和事件条数校验。截图保存在 .local/v04-mobile.png 和 .local/v04-desktop.png。

~~~powershell
pwsh -NoProfile -File infra/test-orders.ps1
~~~

## 商品发布与审核

1. student3 打开「发布闲置」，填写价格、名称、分类、描述。每件商品最多 6 张图片，单张 JPEG 或 PNG 不超过 5 MiB、1200 万像素、最长边 6000。可先保存草稿，提交审核至少需要 1 张图。
2. admin 通过「星集管理 → 商品审核」查看商品并填写驳回原因。student3 在「我的发布」刷新，修改后重新提交。审核通过后 student1 可查看详情和图片，student2 无权查看。observer 无商品审核权限。
3. 启动脚本重复执行 infra/v03.sql 及 infra/admin-v03.sql。若依通过内部接口调用 Core，密钥位于 .local/internal.key，网关不暴露 /internal 路径。商品状态和 review_log 在同一事务内更新，过期版本返回 409。
4. server/common 管理 common-base 与 common-file 两个 Maven 模块。common-file 使用 X-File-Storage 2.3.0，OSS V4 客户端从环境获取密钥。默认 bucket 为 mistom，region 为 cn-beijing，可通过 STARHUB_OSS_BUCKET 和 STARHUB_OSS_REGION 覆盖。OSS 键为 starhub/{id}.jpg。Core 完成解码、转码、权限校验并保存 media_object，浏览器使用受保护的 API 读取。

默认测试不上传新图。以下写入验收会新增一件演示商品、两张图和两条审核记录，当前存储为 OSS 时会真实写入云端。

~~~powershell
$env:STARHUB_WRITE_TEST='1'
try { npm --prefix apps/web test } finally { $env:STARHUB_WRITE_TEST=$null }
~~~

## 一次登录如何工作

- apps/web/src/App.vue 负责登录和设备管理，Market.vue 负责商品页。auth.ts 将访问令牌保存在内存，刷新页面时用 HttpOnly Cookie 恢复会话。关键词、分类、价格区间和排序均由后端完成（V0.6），收藏在本机按用户隔离。
- 5173 → Gateway 8080 → Core 8100。POST /api/v1/auth/login 在 MySQL 核对 BCrypt 密码和校区。StudentSecurity 验证签名、有效期、受众及 Redis 会话，ListingService 按当前用户的校区查询。旧演示头 X-Demo-User 不再生效。
- POST /api/v1/auth/refresh 使用 Redis Lua 轮换刷新凭据并检测重放。访问令牌 15 分钟，设备会话最长 7 天。GET /api/v1/me 与 /api/v1/me/sessions 查询当前身份和设备，DELETE /api/v1/me/sessions/{sid} 移除本人设备，POST /api/v1/auth/logout 退出。写请求需携带 X-StarHub-Client 值 web。
- 5174 → Gateway /admin-api/** → 若依 8200。管理员权限码 starhub:campus:list 保护 GET /starhub/campus。校区范围读取管理库独立的演示表，未与业务库自动同步。
- MySQL 127.0.0.1:13306 使用 starhub_demo、starhub_admin 两个库。Redis 127.0.0.1:16379 使用 DB 0 和 1，关闭持久化，完全重启后需重新登录。原 3306 和 6379 不受影响。
- .local 保存凭据、数据库和日志，已被 Git 忽略。不要分享该目录。该环境仅供本机演示，Redis 未启用密码，若依演示验证码关闭，学生刷新 Cookie 在本地 HTTP 模式关闭 Secure。请勿直接公网部署。

[开发路线](01-roadmap.md) · [架构规划](02-design.md)



