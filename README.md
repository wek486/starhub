<div align="center">

# ⭐ 星集 StarHub

### 开源的校园生活服务平台，学校可以直接部署、按需改造

二手交易 · 校园点单与配送 · 限量抢券 · 即时聊天 · 跑腿 · 社区与失物招领 · 活动签到 · 商家工作台 · 统一用户中心
<br/>网页端 · 微信小程序 / H5 · Windows 桌面端 · 若依管理后台，后端为 Spring Cloud 微服务

[![build](https://github.com/wek486/starhub/actions/workflows/build.yml/badge.svg)](https://github.com/wek486/starhub/actions/workflows/build.yml)
[![release](https://img.shields.io/github/v/release/wek486/starhub?label=release)](https://github.com/wek486/starhub/releases/latest)
[![license](https://img.shields.io/badge/license-MIT-blue)](LICENSE)
![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot)
![Vue](https://img.shields.io/badge/Vue-3-42b883?logo=vuedotjs)
![uni-app](https://img.shields.io/badge/uni--app-H5%20%7C%20微信小程序-2B9939)
![Tauri](https://img.shields.io/badge/Tauri-2%20%2B%20Rust-24C8DB?logo=tauri)

**[🖥️ 在线体验](http://114.55.145.30/)** · **[📦 下载](https://github.com/wek486/starhub/releases/latest)** · **[🚀 部署到学校服务器](#-部署到学校服务器linux)** · **[🏗️ 架构说明](docs/16-architecture.md)**

</div>

<p align="center">
  <img src="docs/screens/web-market.png" width="58%" alt="网页端校园市集"/>
  <img src="docs/screens/mobile-dining.png" width="21%" alt="手机端校园点单"/>
</p>

## 📌 这是什么

星集是一套给**单所学校、按校区隔离**使用的生活服务平台。学生用学校账号（或微信）登录，只看得到本校区的商品、店铺、跑腿和帖子；商家和社团在同一个系统里开店、发券、办活动；学校的管理员在后台审核内容和商家。

项目以 [MIT 许可证](LICENSE)开源。学校、社团和同学可以免费部署、修改、二次分发，包括商用，只需保留版权声明。

> **先体验再决定**：打开 <http://114.55.145.30/>，用 `student1` / `starhub` 登录（[全部演示账号](#-演示账号)）。手机版在 <http://114.55.145.30/h5/>，网页首页的「校园点单」也能直接进去。这是公共演示服务器，大家共用账号，看到别人留下的数据很正常。

## ✨ 功能一览

| 模块 | 学生能做什么 | 商家 / 管理员能做什么 |
|---|---|---|
| **二手市集** | 发布闲置、搜索（中文分词）、收藏、预约面交、双方确认完成 | 后台审核商品、驳回修改 |
| **校园点单** | 按校区选店，餐饮和超市分开；选规格口味、用满减券；自提凭取餐码，或选校园配送并实时看配送员位置；完成后评价门店、商品和配送员 | 学生开店申请与审批；店长上架商品（带图、规格、库存）；店员接单、出餐、派单、核验取餐码；退款售后与经营统计 |
| **限量抢券** | 抢门店优惠券，结果异步返回；到店出示核销 | 店长起草活动，后台审核上线；核销流水、对账与补偿 |
| **即时聊天** | 与卖家、门店实时聊天；离线消息重连后补齐；可拉黑 | 配送群聊：顾客、店员、配送员三方沟通 |
| **跑腿** | 发布跑腿，抢单（每单只有一人成功），取件、送达确认 | 后台审核跑腿员资格；超时自动重新派单 |
| **社区与活动** | 发帖、失物招领、评论、举报；活动报名、凭签到码签到 | 举报达到阈值自动隐藏，后台处置；名额不会超报 |
| **用户中心** | 资料与个人主页、改密与邮箱找回、微信绑定/换绑、登录设备与登录记录、异常登录提醒、隐私设置、黑名单、7 天冷静期注销 | 若依后台的用户管理：查询、禁用、强制下线 |
| **多端登录** | 小程序扫码登录网页和桌面端；可移除任意设备，被移除的设备立刻下线 | 统一通知中心 |

每个能力都有隔离环境下的验收记录：50 人同时预约同一件商品只成交 1 单，1000 个账号抢 100 张券正好发出 100 张，200 人抢 50 个活动名额恰好 50 人成功。详见[质量与验收](#-质量与验收)。

## 🚀 部署到学校服务器（Linux）

一台 **2 核 2 GB、Ubuntu 22.04/24.04** 的云服务器就能跑起精简版：网关、核心、营销、聊天 4 个服务 + Nginx + MySQL + Redis + RabbitMQ。安装脚本只创建 `starhub_*` 数据库和它们自己的账号，同机已有的其他服务不受影响。

**1. 准备**：服务器上先装好 MySQL 8（root 能用 socket 登录）、Java 21、Python 3、curl。

```bash
sudo apt-get install -y openjdk-21-jre-headless mysql-server python3 curl
```

**2. 下载部署包并安装**：从 [Releases](https://github.com/wek486/starhub/releases/latest) 下载 `starhub-linux-*.tar.gz`，或者在开发机上执行 `bash infra/linux/bundle.sh` 自己打包。

```bash
tar -xzf starhub-linux-v1.1.0.tar.gz && cd starhub-linux-v1.1.0
sudo bash linux/install.sh http://你的服务器IP或域名
```

脚本会：开 2 GB swap；安装 Redis、Nginx、RabbitMQ；建库并执行全部迁移；在 `/etc/starhub` 生成随机的 JWT、内部密钥和数据库密码（权限 600）；用 systemd 启动服务；配置 Nginx（网页在 `/`，手机 H5 在 `/h5/`）；开好演示抢券活动和三家演示点餐门店。迁移都是增量的、不删数据，所以脚本可以重复执行，升级时用新的部署包再执行一次即可。

**3. 安装时可以设置的开关**

| 环境变量 | 默认 | 作用 |
|---|---|---|
| `STARHUB_DEMO_PASSWORD` | `starhub` | 演示账号 student1～3 的共用密码。**正式使用前一定要改**，或者删除演示账号 |
| `STARHUB_DINING` | `true` | 是否开通校园点单，并放入三家演示门店。设为 `false` 不开通（网页和 H5 需要用不带 `VITE_DINING=1` 的版本） |

例如：`sudo STARHUB_DEMO_PASSWORD='换成你的强密码' bash linux/install.sh https://market.example.edu.cn`

**4. 正式给同学用之前，请逐项确认**

- [ ] **HTTPS**：给 Nginx 配上证书（例如 certbot），用域名重新执行安装脚本，让聊天的 WebSocket 来源一致。微信小程序只能访问 HTTPS 域名。
- [ ] **演示数据**：改掉或删除 student1～3 演示账号、演示商品、演示门店（`shop` 表 id 1、2、9130101、9130102），并去掉 `/etc/cron.d/starhub-demo` 里每天续期演示活动的任务。
- [ ] **账号来源**：现在没有账号密码注册入口：新同学通过微信小程序一键建号（校区自选，不代表学籍认证），或由学校批量导入 `starhub_demo` 库。对接学校统一认证需要二次开发（Core 的登录模块）。
- [ ] **邮件**（找回密码、绑定邮箱）：给 Core 配置 `STARHUB_MAIL_HOST`、`STARHUB_MAIL_PORT`、`STARHUB_MAIL_USER`、`STARHUB_MAIL_PASSWORD`、`STARHUB_MAIL_FROM`，写进 `/etc/starhub/core.env` 后重启 `starhub@core`。不配置时界面会显示「邮件服务未开通」，其余功能正常。见 [用户中心说明](docs/24-v24-report.md)。
- [ ] **微信小程序**：用学校的小程序 AppID 构建并提交审核，服务端配置 `STARHUB_WECHAT_APP_ID` / `STARHUB_WECHAT_APP_SECRET`。见 [微信登录配置](docs/23-wechat-login.md)。
- [ ] **点餐的经营规则**：试点前定好评论举报的处理人、退款怎么线下办理、商家资质怎么核验。点餐默认**线下结算**，平台不代收代付。见 [校园点单试点说明](docs/19-campus-dining.md)。
- [ ] **备份**：定期 `mysqldump starhub_demo starhub_marketing starhub_im`，并把 `/var/lib/starhub/uploads`（图片）一起备份。
- [ ] **管理后台**：精简部署不含若依后台（2 GB 内存放不下）。需要审核商品、商家和跑腿员时，按下面的完整版在另一台机器或更大的服务器上启动 `admin/` 和 `apps/admin-web`。

**5. 日常运维**

```bash
systemctl status 'starhub@*'                 # 四个服务：core marketing im gateway
journalctl -u starhub@core -n 100            # 看日志；每个请求的 X-Request-Id 贯穿所有服务
sudo bash linux/install.sh https://你的域名    # 用新版本的部署包重新执行即可升级（会先执行增量迁移）
```

手动替换 `/opt/starhub/jars` 里的 jar 时，不要直接覆盖正在运行的文件：先复制成临时文件再改名，然后重启对应服务，否则旧进程会因为找不到类而卡死（安装脚本已经这样处理）。

## 💻 本地完整版（Windows，开发与二次开发）

完整版包含全部服务：Elasticsearch 中文检索、Nacos、若依后台、Windows 桌面端。

需要：JDK 21+、Maven 3.9、Node.js 24、MySQL 8 与 Redis 命令行（`mysqld`、`mysql`、`redis-server` 在 PATH 中）。搜索与抢券另需 RabbitMQ、Elasticsearch，可用 `infra/compose.yaml` 或 `infra/native-start.ps1`。

```powershell
git clone https://github.com/wek486/starhub.git
cd starhub
$env:STARHUB_STORAGE='local'     # 没有阿里云 OSS 凭据时图片存本地 .local/uploads
./infra/start.ps1 -Build         # 初始化本地库、生成随机密码、构建并启动全部服务
# 点餐模拟微信支付：./infra/start.ps1 -Build -MockPayment，见 docs/21-wechat-payment.md
```

打开 <http://127.0.0.1:5173> 学生端、<http://127.0.0.1:5174> 管理后台。停止：`./infra/stop.ps1`。

```powershell
cd apps/mobile; npm ci
$env:VITE_DINING='1'             # 显示校园点单入口（服务端需开启 STARHUB_DINING_ENABLED）
npm run dev:h5                   # 浏览器打开 http://127.0.0.1:5176 ，/api 代理到网关 8080
npm run build:mp-weixin          # 用微信开发者工具导入 dist/build/mp-weixin
```

桌面端：`cd apps/desktop; npm ci; npx tauri dev`，或者下载 [Release](https://github.com/wek486/starhub/releases/latest) 里的安装包。

运维脚本（备份、还原、部署回滚、按请求号查日志）和各服务的端口、环境变量见 [开发与运维手册](docs/00-dev-guide.md)。

## 🔑 演示账号

| 账号 | 密码 | 校区 | 可以体验 |
|---|---|---|---|
| `student1` | `starhub` | 湖畔校区 | 买家：搜商品、预约、聊天、抢券、校园点单、跑腿、社区、个人中心、扫码登录 |
| `student2` | `starhub` | 松林校区 | 跨校区隔离：看不到湖畔校区的商品和店铺 |
| `student3` | `starhub` | 湖畔校区 | 卖家、跑腿员；湖畔咖啡、学一食堂、湖畔便利店的店长（手机版「我的 → 门店工作台」） |

以上是服务器版的密码。本地完整版的密码在第一次初始化时**随机生成**，保存在 `.local/<账号>.key`（已被 `.gitignore` 排除），另有若依的 `admin`（管理员）和 `observer`（只读）：

```powershell
(Get-Content .local/student1.key -Raw).Trim() | Set-Clipboard
```

还有一个纯前端的[离线体验版](https://wek486.github.io/starhub/)，后端在浏览器里模拟，数据只存在你本机，不含点餐。

## 📸 截图

| 网页端：订单与面交 | 管理后台：商品审核 |
|---|---|
| ![订单](docs/screens/web-order.png) | ![审核](docs/screens/admin-review.png) |

| 商家工作台：经营报表 | 商家工作台：店员与邀请码 |
|---|---|
| ![报表](docs/screens/web-merchant-report.png) | ![店员](docs/screens/web-merchant-staff.png) |

| 小程序：市集 | 小程序：校园点单 | 小程序：跑腿大厅 | 小程序：失物招领 |
|---|---|---|---|
| <img src="docs/screens/mobile-market.png" width="200"/> | <img src="docs/screens/mobile-dining.png" width="200"/> | <img src="docs/screens/mobile-errands.png" width="200"/> | <img src="docs/screens/mobile-lostfound.png" width="200"/> |

| 小程序：确认电脑登录 | 小程序：登录设备 | 小程序：活动签到 | 网页端：扫码登录 |
|---|---|---|---|
| <img src="docs/screens/mobile-qr-confirm.png" width="200"/> | <img src="docs/screens/mobile-devices.png" width="200"/> | <img src="docs/screens/mobile-checkin.png" width="200"/> | <img src="docs/screens/web-qr-login.png" width="200"/> |

更多：[聊天与桌面端截图](docs/v09-screens)

## 🏗️ 架构

```mermaid
flowchart LR
  subgraph Clients[客户端]
    W[网页端<br/>Vue 3 + Vite]
    M[小程序 / H5<br/>uni-app]
    D[Windows 桌面<br/>Tauri 2 + Rust]
    A[管理后台<br/>RuoYi-Vue3]
  end
  W & M & D --> G[Gateway<br/>路由 · 令牌桶限流 · 去除伪造头]
  A --> R[RuoYi 后端<br/>权限 · 审计]
  R -- 内部密钥 --> C
  G --> C[Core<br/>账号 · 商品 · 订单 · 跑腿 · 社区]
  G --> MK[Marketing<br/>抢券 · 核销 · 点单 · 配送]
  G --> IM[IM<br/>WebSocket · 配送群聊]
  C -- outbox --> MQ[(RabbitMQ)]
  MQ --> S[Search] --> ES[(Elasticsearch)]
  MQ --> MK
  C & MK & IM --> DB[(MySQL<br/>每个服务独立库与账号)]
  C & MK & IM & G --> RD[(Redis)]
```

| 层 | 选型 |
|---|---|
| 后端 | Java 21 · Spring Boot 4.1 · Spring Security · Spring Cloud Gateway · OpenFeign · MyBatis · JdbcTemplate |
| 中间件 | MySQL 8 · Redis（Lua、令牌桶）· RabbitMQ · Elasticsearch（可选，不可用时降级为 MySQL 搜索）· Nacos（可选）· 阿里云 OSS（可选，默认可存本地） |
| 管理端 | RuoYi-Vue（Spring Boot）+ RuoYi-Vue3（Element Plus） |
| 网页端 | Vue 3 · TypeScript · Vite |
| 小程序 | uni-app（Vue 3），同一套代码构建 H5 和微信小程序 |
| 桌面端 | Tauri 2 · Rust（DPAPI 加密会话、SQLite 离线缓存）· NSIS 安装包 |

```
server/            Maven 多模块：gateway · core · search · marketing · im · common
admin/             若依后端（审核、活动、对账、跑腿员、社区内容、商家、用户管理）
apps/web/          学生网页端
apps/mobile/       uni-app 小程序 / H5（含校园点单与配送）
apps/desktop/      Tauri 桌面聊天端
apps/admin-web/    若依前端
infra/             建库与迁移 SQL、Windows 启动脚本、各版本验收脚本
infra/linux/       Linux 一键安装、打包、演示数据脚本
tests/             验收用的 Node 脚本（并发、故障注入、浏览器）
docs/              设计、每个版本的交付与验收报告
```

更细的设计见 [架构说明](docs/16-architecture.md)（数据归属、请求号怎样贯穿同步与异步链路、故障恢复）和 [技术设计](docs/02-design.md)（状态机、表结构、一致性论证）。

<details>
<summary><b>给二次开发的同学：几个关键设计</b></summary>

- **抢券不超卖**：Redis Lua 原子预占 → Redis Stream 可靠转发到 RabbitMQ → MySQL 事务里靠唯一约束和 `remaining>0` 发券，提交后才 ACK。见 [`claim.lua`](server/marketing/src/main/resources/lua/claim.lua)、[`ClaimWorker`](server/marketing/src/main/java/com/starhub/marketing/ClaimWorker.java)。
- **epoch 栅栏**：重建库存或重新派单时 epoch 加 1，过期实例和旧跑腿员的操作一律拒绝。见 [`Errands`](server/core/src/main/java/com/starhub/core/Errands.java)。
- **outbox**：业务数据和待发事件同一事务落库，异步投递并重试，消费端按消息 ID 去重。见 [`OutboxRelay`](server/core/src/main/java/com/starhub/core/OutboxRelay.java)。
- **幂等**：预约、领券、下单、发消息都接受 `Idempotency-Key`，同键重放返回同一结果，同键不同内容返回 409。
- **限流**：网关 Redis 令牌桶按用户、IP、活动多维度限流，Redis 故障时降级为本地桶。见 [`RateLimiter`](server/gateway/src/main/java/com/starhub/gateway/ratelimit/RateLimiter.java)。
- **全链路请求号**：网关发放 `X-Request-Id`，经 Feign 和 RabbitMQ `correlationId` 传到每个服务的日志。
- **安全**：每个服务独立数据库账号、最小权限；扫码登录的码只存 SHA-256；刷新凭据轮换并检测重放；登录记录只保存打码后的网络地址；仓库里没有任何固定口令，CI 会扫描密钥特征。

</details>

## ✅ 质量与验收

每个版本一个 PowerShell 验收脚本，使用独立的临时 MySQL、临时 Redis 和临时端口，结束时（包括失败时）清理干净，不碰演示库。报告只用 `PASS` / `FAIL` / `BLOCKED` / `NOT RUN` 四种状态，没有实际运行的项目不会写成通过。

```powershell
pwsh -NoProfile -File infra/test-v18.ps1                              # 校园点单与配送（需要 PowerShell 7）
powershell -File infra/test-v24.ps1 -ServerRoot <打包好的副本>/server   # 统一用户中心
```

| 版本 | 内容 | 报告 |
|---|---|---|
| V0.1–V0.5 | 网关、登录与多设备会话、发布审核、预约面交、outbox + RabbitMQ、搜索服务 | [开发手册](docs/00-dev-guide.md) |
| V0.6–V0.8 | ES 中文检索、详情缓存、1000 人抢 100 张券、门店核销、对账与补偿、网关限流 | [V0.6–0.8](docs/08-v06-v07-v08-acceptance.md) · [V0.7](docs/05-v07-report.md) · [V0.8](docs/07-v08-report.md) |
| V0.9–V0.10 | 即时聊天（多实例、离线补齐）、Tauri 桌面端 | [V0.9](docs/10-v09-report.md) · [V0.10](docs/11-v10-report.md) |
| V0.11–V0.14 | 小程序与跑腿、社区与活动、商家工作台、扫码登录与通知中心 | [V0.11](docs/12-v11-report.md) · [V0.12](docs/13-v12-report.md) · [V0.13](docs/14-v13-report.md) · [V0.14](docs/15-v14-report.md) |
| V0.15 | 全链路请求号、备份还原、部署与自动回滚、CI 与自动发布 | [报告](docs/18-v15-report.md) |
| V0.16–V0.22 | 校园点单：学生开店、菜单规格、校园配送与位置共享、订单群聊与交接码、退款售后、模拟微信支付 | [点单说明](docs/19-campus-dining.md) · [支付](docs/21-wechat-payment.md) |
| V0.23 | 微信一键登录、绑定已有账号 | [说明](docs/23-wechat-login.md) |
| V0.24 | 统一用户中心：资料、安全、隐私、黑名单、注销、若依用户管理 | [报告](docs/24-v24-report.md) |

压测原始数据在 [docs/loadtest](docs/loadtest/)。

## ⚠️ 已知限制

- **不收款**：二手和跑腿当面结算；点餐默认线下结算，模拟微信支付只用于本地演示，接入真实支付需要商户号、对账和退款流程。
- **身份**：校区由学生自选，没有对接学校统一认证。
- **规模**：压测都在单机完成，数字只代表测试机。精简部署是单机单实例，升级有几秒到几十秒的中断。
- **点餐**：商品图存在数据库里，大规模使用前应迁移到对象存储；配送员位置共享只在微信小程序里可用；评论的举报与申诉流程需要学校补充。
- **未在真机验证**：微信真机登录、真实 SMTP 发信、小程序定位，需要学校的 AppID 和邮箱后再测。

## 🤝 参与与许可

欢迎提 Issue 和 Pull Request：修 bug、补文档、接入学校认证都很需要。提交前请跑对应模块的测试（`mvn -f server/pom.xml verify`、前端 `npm run build`）。

本项目使用 [MIT 许可证](LICENSE)。管理后台基于 [RuoYi-Vue](https://gitee.com/y_project/RuoYi-Vue)（MIT，见 `admin/LICENSE`）。演示菜品图是脚本生成的文字卡片，仅作示意。

如果它对你的学校或你的学习有帮助，欢迎点个 ⭐ Star！
