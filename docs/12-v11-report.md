# V0.11 小程序与校园跑腿 · 交付报告

> 执行：Claude Code（接替原 Codex 主代理的集成、构建与验收职责）。日期：2026-12-14。
> 状态只用 PASS / FAIL / BLOCKED / NOT RUN 四种，没有实际运行的项目一律标 NOT RUN。
> 后端在临时副本 .local/qa11 中打包；验收使用临时库 shv11&lt;hex16&gt;、临时 Redis 16385、端口 8085/8117/5185，结束后由脚本删除。没有动演示库 starhub_demo、Redis 16379、ES、RabbitMQ 和 OSS。

**结论**：路线图第 11、12 周合并交付。跑腿后端、uni-app 客户端（H5 与微信小程序两种构建）和若依跑腿员审核页已完成。infra/test-v11.ps1 全量 PASS（接口 6 组 + 浏览器 5 项 + 日志扫描）。微信登录绑定与真机验证因没有小程序 AppID 为 BLOCKED。

## 1. 业务规则

- 发布：同校学生填写标题、取件地点、送达地点、备注和酬金（1～200 元，当面结算）。备注只有发布者和接单人能看到，大厅里看不到。
- 资格：学生在“我的”申请成为跑腿员，平台在若依后台审核。PENDING → APPROVED / REJECTED；APPROVED ↔ SUSPENDED。被驳回后可以修改介绍重新申请。
- 抢单：只有 APPROVED 的同校跑腿员可以抢，不能抢自己发布的；每人同时最多进行 2 单。
- 流程：OPEN → ACCEPTED（抢单）→ PICKED_UP（取件）→ DELIVERED（送达）→ COMPLETED（发布者确认）。
- 取消与放弃：发布者在取件前可以取消；跑腿员在取件前可以放弃，单子回到大厅。
- 超时（默认值，可配置）：OPEN 2 小时无人接 → EXPIRED；ACCEPTED 15 分钟未取件 → 收回并重新派到大厅；PICKED_UP 1 小时未送达 → MANUAL_REVIEW；DELIVERED 24 小时未确认 → 自动 COMPLETED。
- 通知：每次状态变化在同一事务里写 errand_notice，回滚的操作不会留下通知。

## 2. 正确性设计

| 问题 | 做法 |
|---|---|
| 50 人同时抢一单 | 一条条件更新 `UPDATE … WHERE id=? AND state='OPEN' AND epoch=?`，行锁串行化后只有一个事务改到 1 行，其余 409 |
| 超时收回后旧跑腿员继续操作 | 每次（重新）派单 `epoch+1`。取件、送达、放弃都必须带当前 epoch；即使同一个人后来又抢到这单，旧请求的 epoch 也已失效 |
| 截止瞬间“取件”与“超时任务”竞争 | 两者都锁同一行并按状态与 epoch 条件更新；到期后用户命令直接 409，只允许任务处理 |
| 同一跑腿员并发抢多单突破上限 | 抢单先 `SELECT … FOR UPDATE` 锁跑腿员行，再数进行中的单；锁顺序固定为跑腿员行 → 跑腿单行，其他路径只锁跑腿单行，不会死锁 |
| 网络超时后重试 | 所有写操作要求 `Idempotency-Key`，与订单共用 trade_request 表；回执与状态变化同事务提交，重放返回首次结果，同键不同参数 409 |
| 视图越权 | OPEN 单对本校可见；其他状态只对发布者和接单人可见；外校一律 404；内部审核接口只接受内部密钥，网关不路由 /internal |
| 刷单与滥发 | 网关令牌桶：每人发布 5 单突发、之后每 5 秒 1 单；每人抢单 10 次突发、每秒 2 次 |

## 3. 改动清单

| 位置 | 内容 |
|---|---|
| infra/v11.sql | errand_runner、errand_task（epoch、reassigned、deadline_at）、errand_log、errand_notice，可重复执行 |
| infra/errand-demo.sql | 演示数据：student3 为已通过的跑腿员，student1 有一单待接；db.ps1 初始化时执行 |
| server/core Errands.java / ErrandController.java | 状态机、抢单、上限、超时任务（ErrandTimeoutJob，库未迁移时只警告一次）、通知、内部审核接口 |
| server/core ErrandsTest.java | 状态机单测 5 组 |
| server/gateway application.yml | errand-post-user、errand-grab-user 两条限流规则 |
| admin RunnerReviewController + admin-web views/starhub/runner + infra/admin-v11.sql | 若依“跑腿员审核”菜单（9009 查看、9010 决定），admin-start.ps1 每次启动执行 |
| apps/mobile | uni-app（Vue 3 + TS）：登录、市集、商品详情、我的券、跑腿大厅、发布、详情与操作、通知、资格申请；同一套代码构建 H5 和微信小程序 |
| infra/test-v11.ps1、tests/v11/* | 隔离验收脚本、接口检查、H5 预览服务器、Playwright 界面检查 |

### 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | /api/v1/errands | 发布（需 Idempotency-Key） |
| GET | /api/v1/errands | 本校待接大厅（不含备注） |
| GET | /api/v1/errands/{id} | 详情，返回当前用户角色 requester / runner / viewer |
| POST | /api/v1/errands/{id}/{grab\|pickup\|deliver\|release\|confirm\|cancel} | 状态命令，body `{ "epoch": n, "reason": "" }`，需 Idempotency-Key |
| GET | /api/v1/me/errands?side=requester\|runner | 我发布的 / 我接的 |
| GET / POST | /api/v1/me/runner | 查看 / 申请跑腿员资格 |
| GET | /api/v1/me/errand-notices | 最近 30 条通知与未读数 |
| POST | /api/v1/me/errand-notices/read | 标记已读到某条 |
| GET | /internal/admin/runners?state= | 若依代理调用，需内部密钥 |
| POST | /internal/admin/runners/{userId}/review | `{ "approve": true/false, "reason": "" }` |

### 小程序登录与会话

H5 与网页端相同：同源 /api，刷新凭据放在 HttpOnly Cookie。微信小程序没有 Cookie 容器，客户端从 Set-Cookie 中取出刷新凭据存在本地存储，刷新时手动带上，访问令牌只放内存。小程序请求地址由构建时的 `VITE_API_BASE` 指定，需要在微信公众平台把该域名加入合法域名。

## 4. 测试结果

| 项目 | 命令 / 位置 | 结果 |
|---|---|---|
| Core 单测（含 ErrandsTest 5 组） | `mvn -o -pl core -am test`（.local/qa11/server） | PASS（9 个测试类全部通过） |
| core、gateway 打包 | `mvn -o -pl core,gateway -am package -DskipTests` | PASS |
| 若依后端编译 | `mvn -o -pl ruoyi-admin -am compile`（.local/qa11/admin） | PASS |
| 若依前端构建 | `vite build`（输出到 .local/qa11/admin-web-dist） | PASS |
| 小程序类型检查 | `vue-tsc --noEmit`（apps/mobile） | PASS |
| H5 构建 / 微信小程序构建 | `npm run build:h5`、`npm run build:mp-weixin` | PASS / PASS（产物 dist/build/mp-weixin） |
| V0.11 隔离验收全量 | `infra/test-v11.ps1 -ServerRoot .local/qa11/server`，日志 .local/v11-run.log | PASS |
| ├ 迁移 | v11.sql 连续执行两次 + errand-demo.sql | PASS |
| ├ functional | 未审核抢单 403；申请 PENDING；内部接口无密钥 403、网关不路由 /internal；驳回必须写原因；不能重复通过；参数校验；同键重放同一单、同键不同内容 409；大厅隐藏备注；外校 404；全流程与角色检查；通知与已读；审计日志 OPEN→…→COMPLETED；接单后发布者取消（跑腿员被拒）；跑腿员放弃后 epoch=2 回到大厅 | PASS |
| ├ grab | 3 轮 × 50 个已审核跑腿员经网关同时抢一单：每轮 1 个 200 + 49 个 409；库中 runner/epoch、ACCEPTED 日志和通知各 1 条 | PASS |
| ├ cap | 同一跑腿员同时抢 6 单：恰好 2 单成功，库中进行中 2 单 | PASS |
| ├ reassign | 取件期限 4 秒：到期后 OPEN/无人/epoch 2/reassigned 1；旧跑腿员用 epoch 1 取件 409；原抢单请求重放返回原结果且不改库；旧 epoch 抢单 409；新跑腿员 epoch 3 完成全流程；审计日志顺序正确 | PASS |
| ├ race | 12 单在各自截止时间 −600～+720 ms 发起取件：5 单取件成功（epoch 1），7 单被重派（epoch 2），没有任何一单两者兼有 | PASS |
| ├ ratelimit | 同一用户连续发布 12 单：5 单成功、7 个 429 | PASS |
| ├ 浏览器（Edge，390 px，截图 .local/v11-screens） | 登录与市集；表单发布；第二个人在大厅抢单并看到备注、倒计时，取件、送达；发布者看到 3 条通知并确认完成；新同学申请跑腿员显示“审核中”且库中为 PENDING | PASS |
| └ 日志扫描 | core 与网关日志中没有 Bearer 令牌和跑腿备注 | PASS |
| 若依“跑腿员审核”页面联调 | 需要启动若依与演示库 | NOT RUN（内部接口本身已在 functional 中验证） |
| db.ps1 执行 v11.sql + errand-demo.sql | 会重建演示库 | NOT RUN（两个文件都已在临时库执行） |
| 微信开发者工具运行、真机、微信登录绑定 | 需要小程序 AppID 与开发者工具 | BLOCKED |
| V0.6～V0.10 回归 | 本版未改动 marketing、search、im；core 只新增类 | NOT RUN（core 全部单测已通过） |

## 5. 遗留

- 微信登录绑定：拿到 AppID 后接 `wx.login` → 后端换 openid → 与已登录账号绑定；当前界面明确标注“未配置”。
- 跑腿人工核实（MANUAL_REVIEW）目前只记录状态并通知双方，后台处置页面留到第 13 周与商家工作台一起做。
- 小程序商品详情只读，预约和聊天引导到网页端或桌面端。
