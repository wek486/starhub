<div align="center">

# ⭐ 星集 StarHub

### 校园全栈项目：每一处并发与故障都用真实运行来证明

二手交易 · 限量抢券 · 即时聊天 · 跑腿抢单 · 社区与活动签到 · 商家工作台 · 扫码登录 · 若依管理后台
<br/>Spring Cloud 微服务 + Vue 3 网页 + uni-app 小程序 + Tauri/Rust 桌面端

[微信一键登录、绑定已有账号与桌面扫码配置](docs/23-wechat-login.md) · [统一用户中心（资料、安全、隐私、黑名单、注销）](docs/24-v24-report.md)

[![build](https://github.com/wek486/starhub/actions/workflows/build.yml/badge.svg)](https://github.com/wek486/starhub/actions/workflows/build.yml)
[![release](https://img.shields.io/github/v/release/wek486/starhub?label=release)](https://github.com/wek486/starhub/releases/latest)
![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot)
![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-Gateway%20%7C%20Nacos-6DB33F)
![Vue](https://img.shields.io/badge/Vue-3-42b883?logo=vuedotjs)
![Tauri](https://img.shields.io/badge/Tauri-2%20%2B%20Rust-24C8DB?logo=tauri)
![uni-app](https://img.shields.io/badge/uni--app-H5%20%7C%20微信小程序-2B9939)
![MySQL](https://img.shields.io/badge/MySQL-8-4479A1?logo=mysql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-Lua-DC382D?logo=redis&logoColor=white)
![RabbitMQ](https://img.shields.io/badge/RabbitMQ-outbox-FF6600?logo=rabbitmq&logoColor=white)
![Elasticsearch](https://img.shields.io/badge/Elasticsearch-CJK-005571?logo=elasticsearch)

**[🚀 在线体验](https://wek486.github.io/starhub/)** · **[📦 下载安装包](https://github.com/wek486/starhub/releases/latest)** · **[🏗️ 架构说明](docs/16-architecture.md)** · **[🎤 答辩脚本](docs/17-defense.md)** · **[📊 压测原始数据](docs/loadtest/)**

</div>

<p align="center">
  <img src="docs/screens/web-market.png" width="49%" alt="网页端校园市集"/>
  <img src="docs/screens/web-chat.png" width="49%" alt="网页端商品聊天"/>
</p>

> **在线体验**：真实后端的服务器版 [114.55.145.30](http://114.55.145.30/)，或纯前端的 [wek486.github.io/starhub](https://wek486.github.io/starhub/)，都用 `student1` / `starhub` 登录（[全部演示账号](#-演示账号)），可以搜商品、预约、和卖家聊天、抢一张咖啡券、试试扫码登录。在线版是浏览器里的模拟后端，数据只存在你本机；真正的并发与故障恢复请按[快速开始](#-快速开始windows)在本地跑完整版。

## ⚡ 一眼看懂

| | 数字 | 证据 |
|---|---|---|
| 🎫 **抢券零超卖** | 1000 个账号共发 4000 次请求，抢 100 张券：**正好发出 100 张，系统错误 0**；907 rps，HTTP p95 500 ms | [原始数据](docs/loadtest/v08-claim-load-unlimited.json) |
| 🛒 **只成交一次** | 50 个买家同时预约同一件商品：**1 单成功，49 个冲突** | [V0.4 订单验收](infra/test-orders.ps1) |
| 🏃 **抢单不双写** | 3 轮 × 50 个跑腿员同时抢一单：**每轮恰好 1 人成功**；超时重派后，旧跑腿员的任何操作都返回 409 | [V0.11 报告](docs/12-v11-report.md) |
| 🎟️ **名额不超报** | 200 人同时抢 50 个活动名额：**恰好 50 人成功**，计数始终等于报名行数 | [V0.12 报告](docs/13-v12-report.md) |
| 💬 **消息不丢不乱** | 两个 IM 实例、丢包 / 重复 / 延迟注入、实例被杀后重启：**序号连续，不重不漏** | [V0.9 报告](docs/10-v09-report.md) |
| 🔁 **能从故障恢复** | MQ 停机后恢复不重复发券；坏版本部署后**自动回滚**；备份还原到新库后删除原库，数据完整 | [V0.8](docs/07-v08-report.md) · [V0.15](docs/18-v15-report.md) |
| ✅ **结论来自真实运行** | 15 个版本，每版一份隔离环境验收报告：临时库、临时 Redis、临时端口，结束自动清理 | [验收是怎么做的](#-验收是怎么做的) |

## 🎯 面试可以聊的技术点

每一条都能在代码和报告里找到出处。

<details>
<summary><b>1. 高并发抢券怎样做到不超卖、不重复发？</b></summary>

同步路径只做 Redis Lua 原子预占（[`claim.lua`](server/marketing/src/main/resources/lua/claim.lua)），立即返回 202；预占结果写入 Redis Stream，由 [`StreamRelay`](server/marketing/src/main/java/com/starhub/marketing/StreamRelay.java) 可靠转发到 RabbitMQ；[`ClaimWorker`](server/marketing/src/main/java/com/starhub/marketing/ClaimWorker.java) 在 MySQL 事务里依靠唯一约束、行锁和 `remaining>0` 发券，提交后才 ACK。重复消息复用原结果。压测后三方核对：MySQL 发放数、Redis 余量、去重持有人数。
</details>

<details>
<summary><b>2. 旧实例“复活”后乱写数据怎么办？（epoch 栅栏）</b></summary>

每次重建库存或重新派单，epoch 加 1；Worker、对账、补偿和跑腿员的每个动作都要带上 epoch，过期的一律拒绝。见 [`Recovery`](server/marketing/src/main/java/com/starhub/marketing/Recovery.java)、[`Errands`](server/core/src/main/java/com/starhub/core/Errands.java)。
</details>

<details>
<summary><b>3. 数据库和消息队列怎样保持一致？（outbox）</b></summary>

业务数据与待发送事件在同一个事务里写入 outbox 表，[`OutboxRelay`](server/core/src/main/java/com/starhub/core/OutboxRelay.java) 异步投递并重试；消费端按消息 ID 去重。搜索索引、交易通知、聊天推送都走这条路。
</details>

<details>
<summary><b>4. 幂等与重试</b></summary>

预约、领券、核销、发消息都接受 `Idempotency-Key` 或客户端消息 ID，与业务行在同一事务落库：同键重放返回同一结果，同键不同内容返回 409。前端遇到 429 用同一个键按 `Retry-After` 退避。见 [`TradeOrders`](server/core/src/main/java/com/starhub/core/TradeOrders.java)。
</details>

<details>
<summary><b>5. 分布式限流与降级</b></summary>

网关里的 Redis 令牌桶按用户、IP、活动多个维度限流（[`RateLimiter`](server/gateway/src/main/java/com/starhub/gateway/ratelimit/RateLimiter.java)）；Redis 超时可以降级为本实例内存桶。原始数据里有限流开、关两组压测对比。
</details>

<details>
<summary><b>6. 即时聊天的顺序、补齐与多实例路由</b></summary>

消息先落库再推送；会话内 `seq` 连续，客户端发现缺口时按 `afterSeq` 补齐；Redis 记录每个用户连在哪个 IM 节点。见 [`Chats`](server/im/src/main/java/com/starhub/im/Chats.java)、[`Dispatcher`](server/im/src/main/java/com/starhub/im/Dispatcher.java)。
</details>

<details>
<summary><b>7. 缓存怎样防击穿、防穿透？</b></summary>

商品详情缓存空值，并发未命中时合并成一次回源，更新后经消息失效（[`ListingCache`](server/core/src/main/java/com/starhub/core/ListingCache.java)）。1 万商品、32 并发压测中，每次请求的详情 SQL 从 1 条降到约 0（[原始数据](docs/loadtest/v06-load.json)）。
</details>

<details>
<summary><b>8. 一个请求出问题时，怎样跨服务排查？</b></summary>

网关统一发放请求号，经 Feign 请求头和 RabbitMQ `correlationId` 传到每个服务，日志 MDC 里都有它；`infra/trace.ps1 -Id` 一次列出所有服务的相关日志。见 [架构说明第 3 节](docs/16-architecture.md#3-一次请求怎样流过系统v015-全链路请求号)。
</details>

<details>
<summary><b>9. 安全设计</b></summary>

每个服务一个独立库和最小权限账号；扫码登录的码与 secret 只存 SHA-256，状态机在 Redis Lua 里（[`QrLogin`](server/core/src/main/java/com/starhub/core/QrLogin.java)）；刷新凭据轮换并检测重放；桌面端会话用 Windows DPAPI 加密；仓库里没有任何固定口令，CI 会扫描密钥特征。
</details>

## 🛠️ 工程化

- **CI**：每次推送都跑仓库卫生检查、服务端与后台 `mvn verify`、三个前端的类型检查与构建，以及 Windows 上的 Tauri 构建与 Rust 测试。
- **自动发布**：推送 `v*` 标签后自动构建服务端、网页、后台、H5、小程序和 Windows 安装包，发布到 [Releases](https://github.com/wek486/starhub/releases)。
- **在线演示**：推送 main 后自动把演示版网页发布到 GitHub Pages。
- **运维脚本**：备份（校验和 + 逐表行数）、还原（防篡改、防覆盖）、部署（健康检查失败自动回滚）、按请求号追踪日志。
- **诚实的验收**：报告只用 `PASS` / `FAIL` / `BLOCKED` / `NOT RUN` 四种状态，没跑的不写成通过。

## ✨ 功能亮点

| 场景 | 怎么做到“只成功一次” | 验收里实际跑过的 |
|---|---|---|
| **二手预约** | 条件 `UPDATE … WHERE status='ON_SALE' AND version=?` + 生成列唯一索引兜底；`Idempotency-Key` 与订单同事务落库 | 50 个买家并发预约 → 1 单成功 49 冲突；旧的超时任务无法取消新预约 |
| **限量抢券** | Redis Lua 原子预占资格 → 可靠转发 → 异步发券；epoch 栅栏防止旧实例复活 | 1000 个账号抢 100 张，库存、领取人数、券码三方核对一致；MQ 停机恢复后无重复发券 |
| **门店核销** | 一张券一次核销，对账与补偿任务可安全重放 | 同一券并发核销只成功一次；对账发现异常可重试/退回/关闭 |
| **即时聊天** | 消息先落 MySQL，outbox 推送 WebSocket；Redis 记录节点路由；客户端按序号补齐 | 两个 IM 实例间推送、丢包/重复/延迟注入、实例崩溃重启后消息不丢不乱 |
| **桌面离线** | Tauri + Rust：DPAPI 加密会话、按账号隔离的 SQLite、分片续传 | 断网重启只靠本地缓存显示会话，恢复后自动补齐；切号缓存隔离 |
| **跑腿抢单** 🆕 | 抢单是一条条件更新；每次（重新）派单 `epoch+1`，跑腿员的每个动作都要带上 epoch | 3 轮 × 50 个跑腿员同时抢 → 每轮恰好 1 人成功；超时重派后旧跑腿员 409；12 次“截止瞬间取件”竞态无一双写 |
| **活动报名** 🆕 | 报名、取消、签到都先锁活动行，计数与报名行同一事务变化；签到是带 `checked_in_at IS NULL` 的条件更新 | 200 人同时抢 50 个名额 → 恰好 50 人成功、计数等于行数；20 次连点签到只记一次；猜签到码被限流 |
| **商家入驻与店员** 🆕 | 开店申请靠生成列唯一键保证“一人一份”；审批锁申请行；邀请码一次性、只存哈希，加入时锁邀请行再条件更新 | 8 个并发审批只建 1 家店；10 人抢同一个邀请码只有 1 人加入；两家店的流水和报表互查一律 403，日报逐日等于流水 |
| **扫码登录** 🆕 | 二维码状态机放在 Redis Lua 里，确认后的第一次轮询原子地把码改成“已用”；键和 secret 只存 SHA-256；桌面端的 secret 和令牌只在 Rust 里 | 20 个并发轮询 → 1 个会话 + 19 个 410；10 台手机抢扫一张码只有 1 台成功；过期码、已用码、被取消的码一律兑换不了 |
| **踢出与补齐** 🆕 | 会话删掉后 IM 巡检以 4401 关闭它的长连接；重登后按序号 `afterSeq` 拉取 | 移除设备 1.4 秒后长连接断开、令牌与刷新全部失效；离线期间的 5 条消息重登后按序补齐，不重不漏 |
| **全链路追踪** 🆕 | 网关统一发放请求号；Feign 调用带上它，RabbitMQ 消息用 `correlationId` 带上它；所有服务的日志都打印它 | 同一次抢券在网关、营销 HTTP、Redis Stream → RabbitMQ → 发券 Worker 四处日志里是同一个 ID；`trace.ps1 -Id` 一次查全 |
| **备份、还原与回滚** 🆕 | 备份带 SHA-256 与逐表行数；还原先验校验和、默认拒绝覆盖；部署健康检查失败自动切回上一版 | 改一个字节的备份被拒；还原到新库、删掉原库后订单 / 消息 / 券都在；坏 JAR 部署 → 自动回滚，数据无损 |
| **网关限流** | Redis 令牌桶，按用户 / IP / 活动多维度，Redis 不可用时可降级为本地桶 | 抢券、发消息、发跑腿都有 429 + `Retry-After`，前端用同一请求号重试 |

还有：Spring Cloud Gateway 统一入口、Nacos 注册与动态配置、双实例下线验证、Elasticsearch 中文检索（CJK 分词）（高亮、联想、游标翻页，ES 宕机自动降级 MySQL）、Redis 详情缓存与失效重试、若依后台审核与权限隔离、请求 ID 全链路日志、阿里云 OSS 私有图片。

## 📸 截图

| 网页端：订单与面交 | 管理后台：商品审核 |
|---|---|
| ![订单](docs/screens/web-order.png) | ![审核](docs/screens/admin-review.png) |

| 商家工作台：经营报表（ECharts） | 商家工作台：店员与邀请码 |
|---|---|
| ![报表](docs/screens/web-merchant-report.png) | ![店员](docs/screens/web-merchant-staff.png) |

| 网页端：扫码登录 | 网页端：通知中心 |
|---|---|
| ![扫码登录](docs/screens/web-qr-login.png) | ![通知中心](docs/screens/web-notices.png) |

| 小程序：确认电脑登录 | 小程序：登录设备与移除 | 小程序：通知 |
|---|---|---|
| <img src="docs/screens/mobile-qr-confirm.png" width="260"/> | <img src="docs/screens/mobile-devices.png" width="260"/> | <img src="docs/screens/mobile-notices.png" width="260"/> |

| 小程序：市集 | 小程序：跑腿大厅 | 小程序：抢单成功 |
|---|---|---|
| <img src="docs/screens/mobile-market.png" width="260"/> | <img src="docs/screens/mobile-errands.png" width="260"/> | <img src="docs/screens/mobile-grabbed.png" width="260"/> |

| 小程序：失物招领 | 小程序：发起人看签到码 | 小程序：签到成功 |
|---|---|---|
| <img src="docs/screens/mobile-lostfound.png" width="260"/> | <img src="docs/screens/mobile-event-code.png" width="260"/> | <img src="docs/screens/mobile-checkin.png" width="260"/> |

更多：[聊天与桌面端截图](docs/v09-screens)

## 🏗️ 架构

```mermaid
flowchart LR
  subgraph Clients[五个端]
    W[网页端<br/>Vue 3 + Vite]
    M[小程序 / H5<br/>uni-app]
    D[Windows 桌面<br/>Tauri 2 + Rust]
    A[管理后台<br/>RuoYi-Vue3]
  end
  W & M & D --> G[Gateway :8080<br/>路由 · 令牌桶限流 · 去除伪造头]
  A --> R[RuoYi 后端 :8200<br/>权限 · 审计]
  R -- 内部密钥 --> C
  G --> C[Core :8100<br/>账号 · 商品 · 订单 · 跑腿 · 社区]
  G --> MK[Marketing :8130<br/>抢券 · 核销 · 对账]
  G --> IM[IM ×2 :8140<br/>WebSocket · outbox]
  C -- outbox --> MQ[(RabbitMQ)]
  MQ --> S[Search :8120] --> ES[(Elasticsearch)]
  MQ --> MK
  C & MK & IM --> DB[(MySQL<br/>每个服务独立库与账号)]
  C & MK & IM & G --> RD[(Redis<br/>会话 · Lua · 路由 · 限流)]
  C --> OSS[(阿里云 OSS<br/>私有图片)]
  N[Nacos<br/>注册 · 配置] -.-> G & C & MK & IM & S
```

更细的设计见 [架构说明](docs/16-architecture.md)（数据归属、请求号怎样贯穿同步与异步链路、故障恢复手段）和 [技术设计](docs/02-design.md)（状态机、表结构、一致性论证）。

## 🧰 技术栈

| 层 | 选型 |
|---|---|
| 后端 | Java 21 · Spring Boot 4.1 · Spring Security · Spring Cloud Gateway · OpenFeign · MyBatis · JdbcTemplate |
| 中间件 | MySQL 8 · Redis（Lua、令牌桶）· RabbitMQ · Elasticsearch（CJK 分词）· Nacos · 阿里云 OSS |
| 管理端 | RuoYi-Vue（Spring Boot）+ RuoYi-Vue3（Element Plus） |
| 网页端 | Vue 3 · TypeScript · Vite · Playwright |
| 桌面端 | Tauri 2 · Rust（reqwest、tokio-tungstenite、rusqlite、Windows DPAPI）· NSIS 安装包 |
| 小程序 | uni-app（Vue 3）· 同一套代码构建 H5 与微信小程序 |
| 测试 | JUnit 5 · Node 测试脚本 · Playwright · PowerShell 隔离验收脚本（临时库、临时 Redis、临时端口，结束自动清理） |

## 📂 目录

```
server/            Maven 多模块：gateway · core · search · marketing · im · common
admin/             若依后端（含星集审核、活动、对账、跑腿员审核、社区内容审核代理）
apps/web/          学生网页端（市集、发布、订单、领券、核销、聊天）
apps/admin-web/    若依前端
apps/desktop/      Tauri 桌面聊天端
apps/mobile/       uni-app 小程序 / H5（市集、我的券、跑腿、社区、活动）
infra/             建库与迁移 SQL、启动/停止脚本、各版本隔离验收脚本
tests/             验收用的 Node 脚本（并发、故障注入、浏览器）
docs/              路线图、技术设计、每个版本的交付与验收报告
```

## 🚀 快速开始（Windows）

需要：JDK 21+、Maven 3.9、Node.js 24、MySQL 8 与 Redis 命令行（`mysqld`、`mysql`、`redis-server` 在 PATH 中）。搜索与抢券另需 RabbitMQ、Elasticsearch，可用 `infra/compose.yaml` 或 `infra/native-start.ps1`。

```powershell
git clone https://github.com/wek486/starhub.git
cd starhub
$env:STARHUB_STORAGE='local'     # 没有 OSS 凭据时图片存本地 .local/uploads
./infra/start.ps1 -Build         # 初始化本地库、生成随机密码、构建并启动全部服务
# 微信小程序点餐模拟支付及若依支付中心可改用 ./infra/start.ps1 -Build -MockPayment，见 docs/21-wechat-payment.md
```

打开 <http://127.0.0.1:5173> 学生端、<http://127.0.0.1:5174> 管理后台。停止：`./infra/stop.ps1`。

**小程序 / H5**

```powershell
cd apps/mobile; npm ci
npm run dev:h5                   # 浏览器打开 http://127.0.0.1:5176 ，/api 代理到网关 8080
npm run build:mp-weixin          # 用微信开发者工具导入 dist/build/mp-weixin
```

**桌面端**：`cd apps/desktop; npm ci; npx tauri dev`，或直接下载 [Release](https://github.com/wek486/starhub/releases/latest) 里的安装包。

**运维脚本**（V0.15）

```powershell
./infra/backup.ps1                                   # 备份三个业务库到 .local/backups/<时间>，带校验和与行数
./infra/restore.ps1 -From .local/backups/<时间> -Map starhub_demo=starhub_demo_copy   # 还原到新库并逐表核对
./infra/deploy.ps1 -Service core -Port 8100 -Jar server/core/target/core-1.0-SNAPSHOT.jar   # 健康检查失败自动回滚
./infra/deploy.ps1 -Service core -Port 8100 -Rollback # 手动回滚到上一版
./infra/trace.ps1 -Id <响应头里的 X-Request-Id>        # 列出这个请求在各服务日志里的每一行
```

各服务的端口、环境变量、启动参数和故障演示步骤见 [开发与运维手册](docs/00-dev-guide.md)。

## 🔑 演示账号

### 服务器版（[114.55.145.30](http://114.55.145.30/)，真实后端）

| 账号 | 密码 | 校区 | 看什么 |
|---|---|---|---|
| `student1` | `starhub` | 湖畔校区 | 买家：搜商品、预约、和卖家实时聊天（WebSocket）、通知、扫码登录 |
| `student2` | `starhub` | 松林校区 | 跨校区数据隔离：看不到湖畔校区的商品 |
| `student3` | `starhub` | 湖畔校区 | 卖家、跑腿员、湖畔咖啡店长（商家工作台） |

手机版（H5）：[114.55.145.30/h5/](http://114.55.145.30/h5/)。这是一台 2 GB 内存的小服务器，跑的是精简部署：网关、核心、聊天、营销 4 个服务 + MySQL + Redis + RabbitMQ，没有 Elasticsearch（搜索自动降级为 MySQL，页面上会提示）和若依后台。公共账号大家共用，看到别人留下的数据很正常。部署脚本见 [`infra/linux/install.sh`](infra/linux/install.sh)。

### 在线体验版（[wek486.github.io/starhub](https://wek486.github.io/starhub/)）

| 账号 | 密码 | 校区 | 看什么 |
|---|---|---|---|
| `student1` | `starhub` | 湖畔校区 | 买家视角：搜商品、预约、联系卖家、抢券、通知、扫码登录 |
| `student3` | `starhub` | 湖畔校区 | 卖家视角：收到“商品被预约”的通知 |

在线版是浏览器里的模拟后端，数据只存在你的浏览器里，登录页有“一键重置”。

### 本地完整版

| 账号 | 校区 | 登录地址 | 用途 |
|---|---|---|---|
| student1 | 湖畔校区 | http://127.0.0.1:5173 | 买家；名下有一单待接的跑腿；有一份待审核的开店申请 |
| student2 | 松林校区 | http://127.0.0.1:5173 | 验证跨校区数据隔离 |
| student3 | 湖畔校区 | http://127.0.0.1:5173 | 卖家；已通过审核的跑腿员；湖畔咖啡店长（可进商家工作台） |
| admin | — | http://127.0.0.1:5174 | 若依管理员：商品审核、活动、对账、跑腿员审核、社区内容审核 |
| observer | — | http://127.0.0.1:5174 | 只读观察员，验证后台权限 |

本地版的密码在第一次初始化时**随机生成**，每台电脑都不一样，保存在 `.local/<账号>.key`（已被 `.gitignore` 排除），所以仓库里没有、也不该有固定口令。复制密码：

```powershell
# PowerShell
(Get-Content .local/student1.key -Raw).Trim() | Set-Clipboard
```

```bat
:: cmd
powershell -NoProfile -Command "(Get-Content .local/student1.key -Raw).Trim() | Set-Clipboard"
```

把 `student1` 换成 `student2`、`student3`、`admin` 或 `observer` 即可，然后在登录框里 Ctrl+V。

**试试扫码登录**：网页或桌面端登录页切到“扫码登录”；手机（或浏览器里的 H5 版）用 student1 登录后进入“我的 → 扫码登录”。微信小程序会打开相机；H5 没有相机，用任意扫码工具读出二维码内容 `starhub:qr:…` 粘贴进去即可。

种子数据：两个校区、四个分类、10 件演示商品（`infra/seed.sql`、`infra/trade-demo.sql`），跑腿演示数据（`infra/errand-demo.sql`）、社区与活动演示数据（`infra/community-demo.sql`）。压测与验收脚本会在**临时库**里批量造账号（如 `v11u200001…200600`）和 1 万条商品，跑完即删，不碰演示库。

## ✅ 验收是怎么做的

每个版本一个 PowerShell 脚本，全程使用独立的临时 MySQL 库与账号、独立 Redis 端口和独立服务端口，结束时（包括失败时）清理干净：

```powershell
# 例：V0.11 跑腿与小程序（只需要 MySQL 13306）
powershell -File infra/test-v11.ps1 -ServerRoot <打包好的副本>/server
# 例：V0.12 社区与活动签到（加 -SkipUi 可跳过浏览器部分）
powershell -File infra/test-v12.ps1 -ServerRoot <打包好的副本>/server
# 例：V0.13 商家工作台（营销服务不需要 RabbitMQ）
powershell -File infra/test-v13.ps1 -ServerRoot <打包好的副本>/server
# 例：V0.14 扫码登录、踢出与通知（加 -DesktopTest 连 Tauri 桌面端一起测）
powershell -File infra/test-v14.ps1 -ServerRoot <打包好的副本>/server -DesktopTest
# 例：V0.15 从空库复现核心流程、请求号追踪、备份还原切换、坏版本自动回滚（需要 RabbitMQ）
powershell -File infra/test-v15.ps1 -ServerRoot <打包好的副本>/server
# 例：V0.24 统一用户中心（自带临时 MySQL 与 Redis）
powershell -File infra/test-v24.ps1 -ServerRoot <打包好的副本>/server
```

| 版本 | 内容 | 报告 |
|---|---|---|
| V0.1–V0.5 | 网关、登录与多设备会话、发布审核、预约面交、outbox + RabbitMQ、搜索服务 | [开发手册](docs/00-dev-guide.md) |
| V0.6 | ES 中文检索、详情缓存、营销服务拆分、Nacos 双实例 | [验收](docs/08-v06-v07-v08-acceptance.md) |
| V0.7 | 1000 人抢 100 张券：Lua 预占、可靠转发、异步发券 | [报告](docs/05-v07-report.md) |
| V0.8 | 门店核销、对账与补偿、epoch 栅栏、网关限流 | [报告](docs/07-v08-report.md) |
| V0.9 | 商品即时聊天：WebSocket、outbox、多实例路由、离线补齐 | [报告](docs/10-v09-report.md) |
| V0.10 | Tauri 桌面端：DPAPI、SQLite 离线缓存、分片文件 | [报告](docs/11-v10-report.md) |
| V0.11 | 小程序 + 跑腿：资格审核、50 人抢单、超时重派、epoch 防旧跑腿员 | [报告](docs/12-v11-report.md) |
| V0.12 | 校园社区：帖子、失物招领、举报自动隐藏；活动报名 200 抢 50、签到码签到 | [报告](docs/13-v12-report.md) |
| V0.13 | 商家工作台：入驻审核、邀请码加店员、权限分级、核销流水、ECharts 日报、店长起草活动 | [报告](docs/14-v13-report.md) |
| V0.14 | 小程序扫码登录网页和桌面端、设备列表与踢出（长连接断开、重登补齐）、统一通知中心 | [报告](docs/15-v14-report.md) |
| **V0.15** | **全链路请求号、备份还原、部署与自动回滚、从空库复现核心流程、CI 与自动发布、在线体验版** | [报告](docs/18-v15-report.md) · [架构](docs/16-architecture.md) · [答辩](docs/17-defense.md) |
| V0.24 | 统一用户中心：资料与个人主页、微信换绑解绑、改密与邮箱找回、登录记录与异常提醒、隐私与黑名单（IM 双向拦截）、7 天冷静期注销、若依用户管理 | [报告](docs/24-v24-report.md) |

压测原始数据（JSON）在 [docs/loadtest](docs/loadtest/)，答辩脚本里有逐项解读。

报告只用四种状态：`PASS` / `FAIL` / `BLOCKED` / `NOT RUN`。没有实际运行的项目不会写成通过，例如“在另一台 Windows 用户下安装桌面端”“微信真机（需要 AppID）”都明确标注为 `NOT RUN` 或 `BLOCKED`。

## 🗺️ 路线图

- [x] 第 1–8 周：交易闭环、搜索、缓存、营销抢券、核销、对账恢复、限流（实习展示版）
- [x] 第 9–10 周：网页聊天、Windows 桌面离线同步
- [x] 第 11–12 周：uni-app 小程序、跑腿发布与抢单、超时重派、通知
- [x] 第 13 周：商家入驻申请与员工权限、核销流水报表
- [x] 第 14 周：社区帖子、失物招领、活动报名与签到
- [x] 第 15 周：小程序扫码登录桌面端、设备踢出、通知中心
- [x] 第 16 周：全链路日志、备份还原、CI 与自动发布、部署回滚演练、架构说明、答辩脚本

完整计划与取舍见 [路线图](docs/01-roadmap.md)。

## ⚠️ 已知限制

- 平台不收款：二手交易当面交付、跑腿酬金当面结算；真实支付、退款、学校身份对接不在当前范围。
- 微信登录绑定需要小程序 AppID，本地演示统一使用账号密码，小程序端明确标注“未配置”。
- 压测都在单机上完成（双实例同机），数字只代表本机环境。
- `deploy.ps1` 是单机版本切换（有短暂停机），不是零停机滚动发布。
- 在线体验版只是界面演示：发布商品、商家工作台和实时推送需要本地完整版本。

## 🤝 致谢

管理后台基于 [RuoYi-Vue](https://gitee.com/y_project/RuoYi-Vue)（MIT，见 `admin/LICENSE`）。

如果这个项目对你理解“并发下怎样才算正确”有帮助，欢迎点个 ⭐ Star！
