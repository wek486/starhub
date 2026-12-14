# V0.15 全链路日志、备份还原、部署回滚与发布 · 交付报告

> 执行：Claude Code（主代理）。日期：2026-12-14。
> 状态只用 PASS / FAIL / BLOCKED / NOT RUN 四种，没有实际运行的项目一律标 NOT RUN。
> 后端在临时副本 .local/qa11 中打包；验收使用临时库 shv15&lt;hex16&gt;（Core）、…m（营销）、…i（IM）及其还原副本 …r / …mr / …ir，每个库族一个最小权限账号，临时 RabbitMQ vhost shv15&lt;hex16&gt;，临时 Redis 16389，端口 8089/8121/8137/8145，结束后（包括失败时）由脚本删除。没有动演示库、starhub_marketing、starhub_im、演示 Redis、默认 vhost、ES 和 OSS。

**结论**：交付路线图第 16 周（全链路日志、备份还原、CI 构建、部署回滚演练、架构说明、答辩脚本）。验收标准“新环境复现核心流程；给出失败案例、修复证据、压测原始数据和已知限制”：`infra/test-v15.ps1` 只用仓库里的 SQL 建出全新环境，经网关跑通登录、预约、聊天、抢券（经 RabbitMQ 发券），再做请求号追踪、备份 → 还原到新库 → 切换 → 删除原库、坏版本自动回滚、手动回滚，全部 PASS。失败案例与修复证据、压测原始数据、已知限制见 [答辩脚本](17-defense.md) 与 [docs/loadtest](loadtest/)。

## 1. 做了什么

### 全链路请求号

| 环节 | 做法 |
|---|---|
| 网关 | `RequestIdFilter`（最高优先级）为每个请求生成 UUID，替换客户端自带的 `X-Request-Id`，写入转发请求头和响应头；访问日志 `requestId=… METHOD /path status=… 12ms route=…`（不带查询串）。限流返回的 429 使用同一个 ID |
| Core / IM / 营销 | 入口过滤器用 `RequestIds.accept()` 接受合法的小写 UUID，否则重新生成（防日志注入）；放进 MDC；访问日志带耗时；日志格式 `logging.pattern.level: "%5p [%X{requestId:-}]"` |
| Feign | Core、IM、营销各有一个 `RequestIdForwarding` 拦截器，把 MDC 里的 ID 带给下游（IM → Core 内部接口、Core → Search、营销 → Core） |
| RabbitMQ | 发布时写 AMQP `correlationId`：Core 的 OutboxRelay 取 outbox 行的 `trace_id`，营销的 StreamRelay 取 Stream 事件的 `traceId`；消费端 `EventInbox` 处理每条消息时把它放回 MDC |
| 消费日志 | 发券 Worker 记录 `claim <请求号> campaign=… result=…`；Search 记录 `indexed listing=… version=… status=…` |
| 排查 | `infra/trace.ps1 -Id <uuid>` 在日志目录里递归查找，按文件分组输出 |

### 备份与还原

- `infra/backup.ps1`：逐库 `mysqldump --single-transaction --routines --triggers --events --hex-blob`，`manifest.json` 记录 mysqldump 版本、每个文件的大小与 SHA-256、每张表的精确行数。
- `infra/restore.ps1`：先核对全部校验和（任何一个不符就整体拒绝）；目标库已存在时不加 `-Force` 拒绝；`-Map 源=目标` 还原到新库；还原后逐表对比行数。账号授权不在备份里，提示运行 `db.ps1`。

### 部署与回滚

- `infra/deploy.ps1`：把 JAR 复制成 `releases/<UTC>-<sha8>.jar`，停止**自己启动的**旧进程（核对 pid 与启动时间），启动新版本并轮询健康地址。
- 进程提前退出或超时不健康 → 记 `UNHEALTHY`（写明原因）→ 自动切回上一版本，退出码 2；没有上一版本退出码 3；回滚也失败退出码 4。
- `-Rollback`：切回上一版本并做健康检查。`deploy.log` 记录每一步。

### CI 与发布

| 工作流 | 触发 | 内容 |
|---|---|---|
| `build.yml` | 每次推送 / PR | 仓库卫生检查（`tests/repo-check.mjs`：不准提交 .local、.env、密钥文件、构建产物、安装包；PowerShell 脚本必须是 ASCII；云密钥 / 私钥 / GitHub 令牌特征扫描）；服务端与若依 `mvn verify`；网页、后台、移动端（新增类型检查）构建；**新增** Windows 上的桌面端构建与 `cargo test --locked` |
| `release.yml` | 推送 `v*` 标签 | 打包服务端 JAR + infra、网页、后台、H5、小程序、Windows 安装包，创建 GitHub Release（使用工作流自带的 GITHUB_TOKEN，不用个人令牌） |
| `pages.yml` | 推送 main | 网页端以演示模式构建，发布到 GitHub Pages |

### 在线体验版

`VITE_DEMO=1` 构建时，`apps/web/src/demo/server.ts` 在浏览器里接管 `/api/v1`，返回与真实网关相同的 `{code,message,data,requestId}` 结构，数据存 localStorage。覆盖登录（密码与模拟扫码）、市集搜索与详情、预约与订单流转、抢券（模拟异步发券的“处理中”）、聊天（无实时推送）、通知中心。普通构建不包含这段代码（构建产物中检索不到其存储键）。

## 2. 新增与修改的文件

- 服务端：common-base `RequestIds`、`EventPublisher`（带请求号的重载）、`EventInbox`（消费时恢复 MDC）；gateway `RequestIdFilter`、`RateLimitFilter`；core `RequestIdFilter`、`RequestIdForwarding`、`RabbitPublisher`、`OutboxRelay`；im `ImGuard`、`RequestIdForwarding`；marketing `MarketingGuard`、`RequestIdForwarding`、`ClaimQueue`、`StreamRelay`、`ClaimWorker`；search `SearchApplication`；四个服务的 `application.yml`。
- 测试：core `RequestIdsTest`（新增）；im `ImContextTest`（修复时序不稳，见第 4 节）；`tests/v15/check.mjs`；`tests/repo-check.mjs`。
- 脚本：`infra/backup.ps1`、`restore.ps1`、`deploy.ps1`、`trace.ps1`、`test-v15.ps1`。
- 前端：`apps/web/src/demo/server.ts`、`main.ts`、`App.vue`（演示提示）、`style.css`、`vite.config.ts`（`STARHUB_BASE`）；桌面端版本号 0.15.0。
- CI：`.github/workflows/build.yml`、`release.yml`、`pages.yml`。
- 文档：`16-architecture.md`、`17-defense.md`、本报告、`release-notes.md`、`docs/loadtest/*.json`（V0.6～V0.8 压测原始数据）、`00-dev-guide.md`、README。

## 3. 实际运行过的测试

| # | 项目 | 命令 | 结果 |
|---|---|---|---|
| 1 | 服务端全部单元与集成测试 | `mvn -o -q -pl core,im,marketing,search,gateway -am test`（副本） | **PASS**，exit 0 |
| 2 | V0.15 隔离验收 | `infra/test-v15.ps1 -ServerRoot .local/qa11/server` | **PASS**，exit 0，明细见下 |
| 3 | V0.14 回归（网关与过滤器有改动） | `infra/test-v14.ps1 -ServerRoot .local/qa11/server` | **PASS**，exit 0（扫码、踢出、通知、网页与 H5、限流、日志扫描全部通过；未加 -DesktopTest，桌面端部分 NOT RUN） |
| 4 | 在线体验版浏览器验收（Playwright + Edge） | 构建 `VITE_DEMO=1`，本地按 `/starhub/` 路径提供 | **PASS** 8/8：演示提示、密码登录、搜索过滤、详情与预约、联系卖家与发消息、抢券到“领取成功”、通知中心、扫码登录 |
| 5 | 网页端类型检查与普通构建 | `vue-tsc --noEmit`；`vite build` | **PASS**；普通构建不含演示代码 |
| 6 | 移动端类型检查 | `npm run type-check` | **PASS** |
| 7 | 桌面端构建与 Rust 测试 | `npm run build`；`cargo test --locked --offline` | **PASS**，4 passed |
| 8 | 仓库卫生检查 | `node tests/repo-check.mjs` | **PASS** |
| 9 | CI / Release / Pages 工作流 | GitHub Actions | 推送后在 GitHub 上运行，结果见 README 徽章与 Actions 页面 |

### 3.1 test-v15 明细

| 步骤 | 检查 | 结果 |
|---|---|---|
| 新环境 | 只用 `infra/*.sql` 建三个库；Core 只读 + SQL 文件里的 GRANT；独立 vhost 与 Redis；Core 由 deploy.ps1 启动；网关、营销、IM 健康检查 UP | PASS |
| flow | 网关返回 UUID 请求号且替换客户端自带的；student1、student3 登录；预约 103 号商品（201，响应体 requestId = 响应头）；就 102 号商品开会话并发消息；创建活动、预热、领券 202 → 轮询到 SUCCEEDED → 我的券里有 | PASS |
| trace | 预约：网关与 Core 日志同一 ID；聊天：网关、IM、Core 的 `/internal/im/listings/` Feign 调用同一 ID；领券：网关、营销 HTTP 202、Worker `claim <ID> … result=` 同一 ID；`trace.ps1 -Id` 三处都列出 | PASS |
| 备份 | 三个库导出，manifest 含校验和与行数 | PASS |
| 防篡改 | 在 dump 末尾追加一行后还原 → 校验和不符，拒绝 | PASS |
| 防覆盖 | 不加 `-Force` 还原到现有库 → 拒绝 | PASS |
| 还原 | 还原到 …r / …mr / …ir：24 / 13 / 7 张表行数全部一致 | PASS |
| 切换 | Core 经 deploy.ps1 重新部署到还原库，营销、IM 重启到还原库，**删除原库**后核对：能登录，订单仍是 RESERVED，消息还在，券仍是 SUCCEEDED | PASS |
| 坏版本 | 部署一个不是 JAR 的文件 → 进程退出 → UNHEALTHY → ROLLED BACK（exit 2）→ 业务核对通过 | PASS |
| 新版本 | 再部署正常 JAR → HEALTHY → 业务核对通过 | PASS |
| 手动回滚 | `-Rollback` → 回到上一版本（与 state.json 的 previous 一致）→ HEALTHY → 业务核对通过 | PASS |
| deploy.log | 包含 UNHEALTHY、ROLLED BACK、ROLLBACK requested | PASS |
| 日志扫描 | 12 个日志文件中没有 `Bearer `、`sh_refresh=`、聊天正文标记 | PASS |
| 清理 | 结束后 MySQL 无 shv15 库与账号、无测试 vhost、测试端口全部释放、备份目录已删 | PASS（人工核对） |

### 3.2 回归

test-v15 在改完 deploy.ps1 的日志措辞后又完整跑了一遍，exit 0，坏版本一行记录为 `UNHEALTHY …（process exited with code 1）`。随后 test-v14（不带 -DesktopTest）exit 0。

## 4. 发现的问题与修复

| 问题 | 原因 | 修复 |
|---|---|---|
| `ImContextTest.pendingOutboxRowsArePublishedByTheRelay` 偶发失败 | 中继按设计在推送发出**之后**才把 outbox 行标记为 SENT，测试在推送刚到达时就断言 PENDING 为 0 | 测试改为最多等待 5 秒轮询，不改业务语义 |
| 验收脚本调用 deploy.ps1 时永不返回 | deploy.ps1 启动的 Java 进程继承了调用方的输出管道，管道不关闭 | 改为 `Start-Process -NoNewWindow -PassThru` 并等待脚本进程本身 |
| `-Schemas a,b,c` 经 `powershell -File` 传入后变成一个字符串 | `-File` 模式下数组参数被拼成逗号分隔的单个值 | backup.ps1 / restore.ps1 按逗号拆分 |
| 预期的“拒绝还原”让验收脚本中断 | PowerShell 5.1 在 ErrorActionPreference=Stop 时把原生命令的 stderr 当成终止错误 | 预期失败的调用放在局部 Continue 作用域里，只看退出码 |
| 坏版本的日志写“after 30 s”，实际 6 秒就发现进程退出 | 日志固定写超时时间 | 写明真实原因：进程退出码或超时 |
| 在线体验版本地预览白屏 | Git Bash 把 `/starhub/` 改写成了 Windows 路径 | 本地构建加 `MSYS_NO_PATHCONV=1`；CI 在 Linux 上不受影响 |

## 5. 没有运行的测试及原因

- **GitHub 上的 Release 与 Pages 工作流**：只能在推送标签 / main 之后由 GitHub 运行，结果以 Actions 页面为准，本报告不预先写成通过。
- **V0.6～V0.13 全量回归**：本版改动集中在网关与各服务的入口过滤器、日志和消息头，选择 V0.14 回归（经网关覆盖登录、扫码、长连接、通知、限流）作为代表；其余为 NOT RUN。
- **千人抢券压测**：本版没有改动抢券路径的业务逻辑，NOT RUN；历史原始数据见 docs/loadtest。
- **零停机滚动发布**：deploy.ps1 是单机版本切换，有短暂停机，不在本版范围。

## 6. 已知限制

见 [答辩脚本第 5 节](17-defense.md#5-已知限制主动说)。
