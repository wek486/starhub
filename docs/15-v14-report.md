# V0.14 扫码登录、设备踢出与通知中心 · 交付报告

> 执行：Claude Code（主代理）。日期：2026-12-14。
> 状态只用 PASS / FAIL / BLOCKED / NOT RUN 四种，没有实际运行的项目一律标 NOT RUN。
> 后端在临时副本 .local/qa11 中打包；验收使用临时库 shv14&lt;hex16&gt;（Core）和 shv14&lt;hex16&gt;i（IM），临时 Redis 16388，端口 8088/8120/8144/5188/5189（桌面端另用 1420），结束后由脚本删除。没有动演示库、starhub_im、演示 Redis、RabbitMQ、ES 和 OSS。

**结论**：交付路线图第 15 周（小程序确认桌面扫码登录、设备列表与踢出、通知中心、多端回归）。验收标准“过期码和已用码不可兑换，踢出后连接断开，重登可补消息”全部用真实服务跑通。infra/test-v14.ps1 全量 PASS（接口 4 组 + 网页与 H5 5 项 + 桌面端 2 项 + 限流 + 日志扫描）。

另外修了一个旧问题：演示库的 starhub 账号缺少 V0.11 跑腿和 V0.12 社区表的写权限，按 db.ps1 搭出来的演示环境里发跑腿、发帖会被数据库拒绝。v11.sql、v12.sql 已补上 GRANT，本版验收里 Core 就用“只读 + SQL 文件里的 GRANT”这套最小权限运行，以后再漏授权会直接在验收里失败。

## 1. 业务规则

### 扫码登录

1. 网页或桌面端请求一张二维码：得到 32 位十六进制的 `code`（画进二维码）和 64 位的 `secret`（只留在发起端）。有效期 120 秒，只能用一次。
2. 已登录的手机（小程序“我的 → 扫码登录”，H5 可粘贴码）扫码：手机看到“要登录的设备：Windows · 星集桌面”，电脑上显示“v1***1 已扫码”（用户名打码）。
3. 手机点“确认登录”或“取消”。
4. 电脑每 1～1.5 秒轮询一次，确认后拿到和账号密码登录完全一样的会话（访问令牌 + HttpOnly 刷新 Cookie）。桌面端由 Rust 发起和轮询，`secret` 与令牌都不进 WebView，会话用 DPAPI 加密落盘。
5. 新会话出现在“登录设备”里，账号收到一条“扫码登录了新设备”的安全通知。

| 情况 | 结果 |
|---|---|
| 码过期（没扫、扫了没确认、确认了但电脑没来取） | 410“二维码已过期，请刷新”，不会发会话 |
| 码已被兑换 | 轮询、扫码、确认都是 410“二维码已使用，请刷新” |
| 另一个账号去扫已被扫过的码 | 409“二维码已被其他账号扫描” |
| 没扫就确认 | 409“请先扫码” |
| 手机点了取消 | 电脑显示“已取消”，这张码对所有人作废 |
| secret 不对 | 和过期一样返回 410，不暴露码是否存在 |

### 设备与踢出

- 手机“我的”页和网页“登录设备”弹窗都能列出所有会话（设备名、最近活跃时间、当前设备标记），可以移除任意一台。
- 被移除的设备：访问令牌、刷新 Cookie、新的聊天票据立即失效；已经打开的聊天长连接在 1～2 秒内被服务端以 4401 关闭。其他设备不受影响。
- 重新登录（扫码或密码）后，用断线前最后一个序号 `afterSeq` 拉一页，错过的消息按顺序补齐，不重不漏；推送随新连接恢复。

### 通知中心

统一的 `user_notice` 表，四类：交易、跑腿、社区、账号安全。

| 事件 | 通知谁 |
|---|---|
| 商品被预约 | 卖家 |
| 预约取消 | 对方（自己取消的不通知自己） |
| 预约超时、转人工 | 双方 |
| 已交付 | 买家 |
| 交易完成 | 卖家（系统自动完成时双方） |
| 跑腿状态变化 | 和 V0.11 的跑腿通知同一个事务写入 |
| 帖子有新评论 | 作者（自己评论不通知） |
| 帖子被举报自动隐藏、被平台隐藏 / 恢复 | 作者，附原因 |
| 密码登录、扫码登录 | 本人 |

- 每条带去重键（如 `order:<id>:<state>`、`comment:<id>`、`login:<sid>`），接口重放、重试不会产生重复通知。
- 列表按类筛选、游标翻页；可以单条已读、按类全部已读、全部已读。网页顶栏铃铛和手机“我的”页显示未读数，每 30 秒或切换页面时刷新。
- 写通知失败不影响主业务：订单、跑腿、评论在同一事务里写；登录通知是尽力而为，失败只记日志。

## 2. 正确性设计

| 问题 | 做法 |
|---|---|
| 多个窗口同时轮询同一张已确认的码 | Redis Lua 原子地把 CONFIRMED 改成 CONSUMED 再返回用户，只有一个请求能拿到会话；验收 20 个并发轮询 → 1 个 200 + 19 个 410 |
| 多台手机同时扫同一张码 | Lua 里只有 PENDING 才能变成 SCANNED 并绑定扫码人；10 个账号并发扫 → 1 个 200 + 9 个 409 |
| 码被截获后冒领 | 轮询必须同时带 code 和 secret；扫码与确认必须是同一个已登录账号；确认只能在 SCANNED 状态下由扫码人做 |
| Redis 泄露 | 键是 `sha256(code)`，secret 只存 SHA-256；验收扫描 Redis 里没有任何明文码或 secret |
| 日志泄露 | 验收收集本次运行出现过的全部码和 secret（40 个），在 Core、网关、IM 的日志里逐一搜索，结果为 0；同时检查没有 Bearer 令牌、刷新 Cookie 和聊天正文 |
| 刷码、暴力轮询 | 网关按 IP 限流：取码突发 10 次、之后每 5 秒 1 次；轮询突发 40 次、每秒 4 次；扫码按人突发 10 次、每 2 秒 1 次 |
| 踢出后长连接还活着 | 沿用 IM 的会话巡检：会话从 Redis 删除后，持有它的 WebSocket 被 4401 关闭；验收实测 1.4 秒 |
| 通知重复 | `(user_id, dedupe)` 唯一键 + `INSERT … ON DUPLICATE KEY UPDATE id=id` |
| 看别人的通知 | 所有查询和已读更新都带 `user_id = 当前用户`；验收里别人的已读请求对作者的未读数没有影响 |

## 3. 改动清单

| 位置 | 内容 |
|---|---|
| infra/v14.sql | user_notice 表（类别检查约束、去重唯一键、分页与未读索引）和 starhub 账号的写权限；可重复执行，db.ps1 自动执行 |
| infra/v11.sql、infra/v12.sql | 补上跑腿、社区、活动表缺失的 GRANT（见开头） |
| server/core QrLogin.java | `/api/v1/auth/qr`、`/poll`、`/scan`、`/confirm`，Redis 哈希 + Lua 状态机 |
| server/core NoticeCenter.java、NoticeController.java | 写入、分页、未读、已读；订单、跑腿、社区、登录的通知规则 |
| server/core AuthController、TradeOrders、Errands、Community、StudentSecurity | 接入通知；扫码接口的匿名放行 |
| server/core QrLoginTest.java | 码格式、设备名兜底、用户名打码、通知文本截断 |
| server/gateway application.yml | qr-start-ip、qr-poll-ip、qr-scan-user 三条限流规则 |
| apps/web QrLogin.vue、Notices.vue、notices.ts、auth.ts、App.vue、Market.vue | 登录页“账号登录 / 扫码登录”切换（二维码组件按需加载）；顶栏铃铛与未读数；通知页；顶栏在 1280 px 下不再折行 |
| apps/mobile pages/qr、pages/notices、pages/me、pages/errands | 扫码确认页；统一通知页；“我的”页的通知入口、扫码入口、登录设备列表与移除 |
| apps/desktop main.rs、api.ts、auth.ts、Login.vue | Rust 命令 qr_start / qr_poll；登录页默认扫码，可切回账号密码 |
| infra/test-v14.ps1、tests/v14/* | 隔离验收、接口检查、网页 + H5 浏览器检查、桌面端检查 |
| infra/test-*.ps1 | 各版本验收的建库清单加上 v14.sql（Core 现在会写通知表） |

### 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | /api/v1/auth/qr | `{ "device": "…" }` → `{ code, secret, expiresIn, expiresAt }`，匿名 |
| POST | /api/v1/auth/qr/poll | `{ code, secret }` → `{ state, scannedBy, grant }`，确认后同时设置刷新 Cookie，匿名 |
| POST | /api/v1/auth/qr/scan | `{ code }` → `{ device, expiresAt }`，需登录 |
| POST | /api/v1/auth/qr/confirm | `{ code, approve }` → `{ state }`，需登录 |
| GET | /api/v1/me/notifications?kind&before&limit | 通知列表（倒序，游标翻页，limit 1～50） |
| GET | /api/v1/me/notifications/unread | `{ total, byKind }` |
| POST | /api/v1/me/notifications/read | `{ id }` 或 `{ upTo, kind? }`，返回最新未读数 |

## 4. 测试结果

| 项目 | 命令 / 位置 | 结果 |
|---|---|---|
| Core 单测（QrLoginTest 4 项及原有单测） | `mvn -o -pl core -am test`（.local/qa11/server） | PASS |
| core、gateway、marketing、im 打包 | `.local/qa11/sync.sh` | PASS |
| 网页端类型检查与构建 | `vue-tsc --noEmit`、`vite build`（主包 180 KB，二维码组件单独 28 KB） | PASS |
| 小程序端类型检查与构建 | `vue-tsc`、`build:h5`、`build:mp-weixin` | PASS |
| 桌面端类型检查、Rust 构建与单测 | `vue-tsc`、`cargo build --offline`、`cargo test --offline`（4 项） | PASS |
| V0.14 隔离验收全量 | `infra/test-v14.ps1 -ServerRoot .local/qa11/server -DesktopTest`，日志 .local/v14-run.log | PASS |
| ├ 迁移与权限 | v14.sql 连续执行两次；Core 只用 SELECT + SQL 文件里的 22 条表级授权运行，脚本确认账号没有 ALL、DELETE、DROP、ALTER | PASS |
| ├ qr | 格式错 400；扫码、确认要登录；写请求要客户端头；未知码 410；PENDING → SCANNED（打码 v1***1）→ CONFIRMED，确认幂等；同一手机可重复扫，别的账号扫、确认 409；20 个并发轮询 → 1 个会话 + 19 个 410；拿到的会话能访问 /me、能刷新、出现在设备列表；用过的码轮询、扫码、确认都 410；取消后不能再确认、别人不能再扫；6 秒后未扫码和“已确认未领取”的码都 410 且不发会话；10 个账号并发扫 → 1 个 200 + 9 个 409；Redis 中没有明文码和 secret；账号收到扫码登录通知 | PASS |
| ├ kick | 密码登录的电脑和扫码登录的桌面各开一条聊天长连接；电脑移除桌面会话 → 桌面连接 1.4 秒内以 4401 关闭，旧令牌、刷新 Cookie、新票据都 401，电脑和它的连接不受影响；卖家在此期间发 5 条消息；桌面重新扫码登录，按 afterSeq 拉到的正好是这 5 条、序号连续，新连接能收到之后的推送 | PASS |
| ├ notices | 未登录 401；密码登录写安全通知；预约（重放一次）卖家只收到 1 条，买家自己取消 → 卖家收到、买家没有；接单 → 发单人收到跑腿通知，V0.11 跑腿通知接口照旧；评论（重放一次）→ 作者 1 条，作者自己回复不通知；隐藏、恢复各 1 条带原因；隐藏期间评论被拒且不产生通知；数据库计数一致；按类未读数；每页 1 条翻完 4 条、倒序、无重复；别人看不到也标不了作者的通知；单条已读、按类已读、全部已读；非法参数 400 | PASS |
| ├ 浏览器（Edge，网页 1280 px + H5 390 px，截图 .local/v14-screens） | 网页显示二维码 → H5 打开扫码页看到“电脑 · Edge · 扫码”，网页显示打码的扫码人 → 手机确认，网页进入市集，铃铛显示安全通知，点开进入“登录设备”；闲置的码 6 秒后变“已失效”，刷新得到新码，手机再扫旧码提示过期；手机“我的”页移除这台电脑，电脑刷新后回到登录页；手机通知页列出登录记录、全部已读、按类筛选 | PASS |
| ├ 桌面端（Tauri 调试版，独立数据目录，结束后删除） | 启动即为扫码页，页面里没有 64 位 secret；手机确认后进入聊天主界面，会话加密落盘，手机设备列表里出现“Windows · 星集桌面”；退出后新码 6 秒过期，刷新得到新码，旧码 410 | PASS |
| ├ limits | 同一 IP 连续取 14 张码 → 9 个 200 + 5 个 429；同一张码 60 次轮询 → 40 个 200 + 20 个 429 | PASS |
| └ 日志扫描 | 6 个服务日志，40 个码和 secret 都没有出现；没有 Bearer 令牌、刷新 Cookie、聊天正文 | PASS |
| V0.11～V0.13 回归（Core 改动涉及订单、跑腿、社区） | `infra/test-v11.ps1`、`test-v12.ps1`、`test-v13.ps1`（-ServerRoot .local/qa11/server），日志 .local/v14-regress-*.log | PASS（三个脚本全量通过，含各自的浏览器部分） |
| 微信开发者工具里真机扫码 | 需要真实 AppID 和手机 | NOT RUN（mp-weixin 构建通过；扫码页在 H5 上用输入框代替相机，验收走的是 H5） |
| db.ps1 执行 v14.sql 与补充的 GRANT | 会重建演示库 | NOT RUN（已在临时库执行，并以同样的授权运行 Core） |
| V0.7、V0.8 营销回归、V0.9 桌面端全链路（tests/live.mjs） | 需要 RabbitMQ 独立 vhost / 较长时间 | NOT RUN（本版没有改领券、核销和聊天收发代码） |

回归说明：第一次回归 V0.11、V0.12 PASS，V0.13 的日志扫描把控制台记录文件（.local/v13-run.log，里面有“no Bearer tokens”这句总结）也当成服务日志扫描，误报失败。已把扫描范围限定为服务日志。修正后（含网页顶栏修正）按 V0.14 → V0.11 → V0.12 → V0.13 顺序完整复跑一轮，四个脚本退出码都是 0；之后只改了 H5 截图前等待提示框消失，V0.14 又全量跑了一次，PASS。

## 5. 遗留

- 通知目前靠轮询（30 秒或切换页面）刷新未读数，没有走 WebSocket 推送；聊天消息仍是实时的。
- 订单通知在网页上能直接跳到订单；跑腿和社区通知在网页上提示“在小程序查看”，因为这两块只有小程序端页面。
- 桌面端截图里的会话列表停在“正在加载”，因为测试账号没有会话，截图在连接建立前拍下；功能断言（进入聊天主界面、会话加密落盘）不受影响。
- 二维码有效期 120 秒，验收里用 6 秒加快测试；可用 `starhub.qr.ttl-seconds`（2～600）调整。
