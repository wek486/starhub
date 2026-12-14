# 星集 V0.6 / V0.7 / V0.8 联合验收报告（独立验收）

- 验收方：Claude（独立集成测试与质量验收，代替 Explore 子代理；不开发 V0.9）
- 验收日期：2026-12-13（本地时区 UTC-6）
- 机器可读汇总：`.local/acceptance-summary.json`
- 判定口径：只以真实运行结果、数据库记录和业务一致性为准；未运行或受阻的项目标为 NOT RUN / BLOCKED，不计为通过。

## 1. 结论

| 版本 | 结论 | 说明 |
|---|---|---|
| V0.6（剩余项） | PASS | 静态模式与 Nacos 隔离模式全量通过（使用 V0.8 JAR）；V0.4 订单、V0.5 消息回放回归通过 |
| V0.7 | PASS | 静态与 Nacos 模式全量通过；1000 账号 × 4 请求抢 100 张：发放 100、持有人 100、超卖 0、重复 0、未决 0 |
| V0.8 | PASS（修复后） | 第一次全量运行发现 1 个产品 P1（同一幂等键并发核销返回 503）和验收脚本缺陷，均已修复；修复后静态模式与 Nacos 模式各完整跑一轮（无任何 Skip）全部通过 |
| 跨版本回归 | PASS | Maven verify 111 测试、RuoYi 编译、学生端/后台前端构建与类型检查、V0.4~V0.8 全部隔离验收脚本、浏览器 21 项真实走查 |

是否建议进入 V0.9：见第 20 节。

## 2. 环境与版本

- Windows 11 家庭中文版，只有 Windows PowerShell 5.1（无 pwsh 7），代码页 65001。
- JDK 25（本机安装），Maven 3.9.16 离线仓库，Node 24.18.0 / npm 11.16，Edge（Playwright channel msedge）。
- 中间件（项目自带原生版本）：MySQL 8.0.45（13306，数据目录 .local/mysql）、Redis 8.10.3（每个测试独立实例）、RabbitMQ 4.0.7（5673，无管理插件）、Elasticsearch 8.17.3（9201）、Nacos 3.3.1（8848）。
- 验收开始时的基线（`.local/qa08b/env-before.txt`）：只有用户自己的 MySQL80（3306/33060）在监听，演示栈（13306、16379、5673、9201、8848、8080、8100、8130、8200、5173、5174）全部未运行。为验收由我启动了 MySQL 13306、RabbitMQ、ES、Nacos，结束时全部停止（第 18 节）。
- 构建副本：`.local/qa08b/`（server/、infra/、tests/、admin/ 的拷贝）。所有测试脚本用 `-ServerRoot .local/qa08b/server` 运行，不使用仓库里的旧 JAR。
- 过程中机器在 16:46 重启过一次，中断了一轮 V0.8 运行；重启后恢复中间件、清理了该轮遗留的 shv08 临时库/账号/vhost/文件后整轮重跑（第 18 节）。

## 3. 执行命令

```
# 构建与单测（副本）
mvn -B -ntp -o -f server/pom.xml verify                       # .local/qa08b
mvn -B -ntp -o -f admin/pom.xml package                       # .local/qa08b
npx vue-tsc --noEmit; npx vite build                          # apps/web、apps/admin-web（输出到 .local/qa08b）
# 隔离验收（仓库根目录）
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v06.ps1 -ServerRoot .local/qa08b/server [-Nacos]
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-orders.ps1 -ServerRoot .local/qa08b/server [-Async]
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1 -ServerRoot .local/qa08b/server [-Nacos]
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v08.ps1 -ServerRoot .local/qa08b/server [-Nacos]
# 浏览器与若依（验收专用，隔离临时栈）
powershell -NoProfile -ExecutionPolicy Bypass -File .local/qa08b/browser-qa.ps1
```

## 4. Maven verify

`mvn -B -ntp -o -f server/pom.xml verify`（副本含 server/ 与 infra/ 同级目录；Codex 早先 qa08a 副本 23 个 marketing 错误是因为副本缺 infra/，测试读取 ../../infra/marketing.sql，属于副本问题，不是业务缺陷）。

| 模块 | 测试数 | 成功 | 失败 | 错误 | 跳过 |
|---|---|---|---|---|---|
| common-file | 1 | 1 | 0 | 0 | 0 |
| core | 40 | 40 | 0 | 0 | 0 |
| gateway | 12 | 12 | 0 | 0 | 0 |
| search | 6 | 6 | 0 | 0 | 0 |
| marketing | 52 | 52 | 0 | 0 | 0 |
| 合计 | 111 | 111 | 0 | 0 | 0 |

- BUILD SUCCESS（首次 54 s，日志 `.local/qa08b/logs/mvn-verify.log`，Surefire XML 已核对）。
- 修复 Merchants.java 后：先 marketing 及依赖模块 verify 52/52；全部 V0.8 运行结束后再完整跑一次 `mvn -B -ntp -o -f server/pom.xml verify`：BUILD SUCCESS，1+40+12+6+52 = 111，0 失败 0 错误 0 跳过（`logs/mvn-verify-final.log`）。
- RuoYi `mvn -o -f admin/pom.xml package`：成功。`vue-tsc --noEmit`（apps/web）：0 错误。学生端与后台 vite build：成功（后台产物含 campaign、reconcile 页面分块）。
- 语法：infra 下 18 个 .ps1 在 5.1 解析器下 0 错误且全为 ASCII；tests/v06~v08 与 apps/web 的 .mjs 均通过 `node --check`。

## 5. V0.6

| 项目 | 静态模式 | Nacos 模式 |
|---|---|---|
| 筛选/排序与 SQL 一致（35 组、1071 页） | PASS | PASS |
| 相关性、分词、高亮、联想（≤8、同校区、在售） | PASS | PASS |
| 游标跨 Core/搜索实例、篡改 400、过期与释放 410 | PASS | PASS |
| 翻页期间写入：3644 条无重复无缺漏 | PASS | PASS |
| ES 故障 → MySQL keyset 回退（981 条与 SQL 一致） | PASS | PASS |
| Redis 缓存失效（审核/改价/下架/预约/取消/超时/完成）与 200 并发回填（findOne=1） | PASS | PASS |
| 缓存故障回退 MySQL 后恢复 | PASS | PASS |
| RabbitMQ 隔离队列（listing-cache 与 search 队列独立） | PASS | PASS |
| 营销路由：伪造身份头被忽略、登出生效、Core 路由不受影响 | PASS | PASS |
| Nacos 注册发现（网关 8081、Core 8111、搜索 8123+8124、营销 8131，分组 = 测试 schema，不进共享 STARHUB 组） | — | PASS |
| OpenFeign 真实 POST（listings/suggest/release）+ LoadBalancer 双实例轮询（6/6） | — | PASS |
| Nacos 配置热更新（独立命名空间，limit 100 → 7 → 100，两实例无重启生效） | — | PASS |
| 搜索实例下线/上线：同一游标在 8123 → 8124 → 8123 间翻页，下线实例零流量 | — | PASS |
| 网关 lb:// 跟随注册表：营销实例下线 → 503，上线 → 200；营销 → Core 走 Feign + LB | — | PASS |
| UI（Edge）：总数、增量加载、返回保持滚动、转义、联想、筛选、过期游标、390px、设备撤销、降级横幅（9 项） | PASS | PASS |
| 负载：详情接口缓存开/关 | 开 p95 28.1/26.8/17.7 ms，关 37.0/30.4/21.3 ms，错误 0，详情 SQL/请求 0.0001 vs 1.0 | 开 p95 26.5/25.9/15.3 ms，关 36.2/27.6/22.3 ms，错误 0 |
| V0.4 订单全流程（50 买家 1 成单 49 冲突、重放、隔离、卖家取消、8 并发重试、两种过期路径、Edge 买卖双方 390/1280） | PASS（同步） | — |
| V0.5 消息回放（投递、去重、改价、下架、回放、重建、校区搜索；畸形消息隔离到 invalid 队列） | PASS（异步） | — |

隔离方式：test-v06 原来启动的 V0.8 营销实例没有隔离（见 QA-01），修复后使用 shv06&lt;hex&gt;m 独立库与最小权限账号、测试 vhost、测试 Core 地址；Nacos 检查改为独立脚本 tests/v06/nacos-check.mjs，只在测试命名空间发布配置、只上下线测试分组实例，结束后删除命名空间。原 infra/test-nacos.ps1 针对演示栈并修改共享配置，且依赖 PS7，未运行（第 15 节）。

## 6. V0.7

| 项目 | 静态 | Nacos |
|---|---|---|
| 校验、草稿编辑、两实例 12 次并发预热、预热后不可编辑 | PASS | PASS |
| 无 token 401、伪造身份头忽略、跨校区 404、缺 X-StarHub-Client 拒绝 | PASS | PASS |
| 同键 10 并发 → 一个 requestId；不同键 10 并发 → ALREADY_CLAIMED；键绑定活动（同键不同内容） | PASS | PASS |
| 结果仅本人可查、我的券、重新登录可见；登出后领取被拒 | PASS | PASS |
| 未开始 NOT_STARTED、开始后受理、结束 ENDED；售罄 SOLD_OUT | PASS | PASS |
| 库存键丢失 → 503 + 暂停 → 诊断 → 禁止盲目预热 → 重建 → 恢复，持有人保留 | PASS | PASS |
| 故障：消费者暂停积压、relay 发布后未 XACK 由另一实例接管、提交后未 ACK 重投 | PASS | PASS |

1000 个不同账号、100 张券、每人 1 次 + 3 次重试 = 4000 请求，全部经真实登录和网关：

| 指标 | 静态 | Nacos |
|---|---|---|
| 发放 / 持有人 / MySQL 剩余 / Redis 剩余 | 100 / 100 / 0 / 0 | 100 / 100 / 0 / 0 |
| 超卖 / 重复持有 / 重复请求 / 未决 | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 |
| Stream pending / 队列 ready+unacked | 0 / 0+0 | 0 / 0+0 |
| 202（含同键重放 202）/ 售罄 / 已领 / 同键成功 | 111 / 3600 / 244 / 45 | 102 / 3600 / — / — |
| 系统错误率 | 0 | 0 |
| 吞吐 | 834 rps | 619 rps |
| 延迟 p50/p95/p99 | 180 / 613 / 748 ms | 265 / 753 / 883 ms |
| 异步收敛 | 1420 ms | — |

说明：202 次数大于 100 是因为同一用户同键重试会得到同一个 requestId 的 202；按用户去重后受理正好 100（acceptedUsers=100）。Nacos 模式运行时我同时在跑浏览器临时栈，吞吐偏低属环境竞争。
“库存失败补偿”在 V0.7 只有单元测试；本次在 V0.8 恢复 5 中用真实中间件补测（第 11 节）。

## 7. V0.8

### 7.1 升级
V0.7 基线库写入 V0.7 数据后执行两轮 marketing.sql + marketing-v08.sql：列、索引、检查约束与全新 V0.8 库完全一致；原有券、券码、VERIFY 补偿保留，epoch=1；重复执行安全。PASS。只在临时库（shv08&lt;hex&gt;u / f）执行，演示库未升级。

### 7.2 商家核销功能
| 项目 | 结果 |
|---|---|
| 匿名 401、学生 403、店员只见本店、伪造头忽略 | PASS |
| 券列表部分隐藏（AB••••••••YZ），完整码只给本人 | PASS |
| 预览规范化输入；他店与未知码同为 404（不泄露存在性）；非成员 403 | PASS |
| 同键 8 并发打两个实例 → 1 次核销 + 7 次重放；新键 → ALREADY_REDEEMED；UTC 存储、门店时区展示 | PASS（修复 QA-03 后） |
| 同键不同码 → KEY_REUSED 且无变更；已核销显示“已核销”、码隐藏 | PASS |
| 活动结束后仍可核销；过期券拒绝并显示“已过期”；库存不变 | PASS |
| 核销历史部分隐藏、只限本店 | PASS |
| 停用店员（从未启用、会话中被停用）预览与核销 403（QA 新增） | PASS |
| 过期 token、他钥签名 token 401（QA 新增） | PASS |
| 登出后店员会话被拒 | PASS |
| 网关 429 + Retry-After + 统一错误体，其他用户不受影响 | PASS |
| 事务回滚：记录写入失败 → 券仍 ISSUED、无核销行、无键结果；重启后同键只核销一次 | PASS |
| 日志中不出现完整可用券码（8 个码扫描） | PASS |
| Playwright merchant.spec.ts（桩 + 实链路，Edge）7 项 | PASS |

### 7.3–7.8 压测、120 并发核销、六类 MQ 故障、Redis 恢复与对账
见第 8~11 节。

### 7.9 Nacos 模式
`test-v08.ps1 -Nacos`（服务注册到独立分组 shv08&lt;hex&gt;，网关 lb:// 路由）完整一轮全部通过：功能 10 项、Playwright 7 项、三组压测、六类 MQ 故障、六组 Redis 恢复、回滚、21 个活动对账与独立审计（450 = 93 + 357，核销 7 = 记录 7）。

- 限流开：441 rps，p50/p95/p99 8/489/649 ms，429 共 1613，系统错误 0，发券 p95 1851 ms。
- 限流关：1415 rps，p50/p95/p99 133/242/304 ms，系统错误 0，发券 p95 1121 ms。
- 两轮都是发放 100、持有人 100、库存 0、重复 0。
- 并发恢复本轮为 [409×5, 200]：只有一次重建成功，epoch 1→2，库存 7，同样满足每次成功 +1、库存不回到全量。

证据：`.local/qa08b/evidence/v08-nacos/`。

## 8. 限流开/关对比（1000 × 4 抢 100）

| 指标 | 限流开 | 限流关 |
|---|---|---|
| 逻辑请求 / 实际 HTTP 请求 | 4000 / 5700 | 4000 / 4000 |
| 退避重试（429 次数） | 1700（同键退避后全部完成，退避后仍被限 0） | 0 |
| 202 / 200（同键成功）/ 409 | 109 / 51 / 3840 | 110 / 36 / 3854 |
| 其中售罄 / 已领 | 3600 / 240 | 3600 / 254 |
| 系统错误 | 0 | 0 |
| 发放 / 去重持有人 | 100 / 100 | 100 / 100 |
| 库存一致（MySQL 0 = Redis 0，平衡） | 是 | 是 |
| HTTP p50/p95/p99 | 6 / 418 / 646 ms | 111 / 199 / 231 ms |
| 受理 p50/p95/p99 | 362 / 573 / 583 ms | 147 / 176 / 198 ms |
| 吞吐 | 447 rps（含退避等待） | 1699 rps |
| 异步发券 p50/p95/p99 | 704 / 1218 / 1270 ms | 524 / 918 / 936 ms |
| 收敛 / 对账 | 952 ms / ok | 956 ms / ok |

结论：限流开时 30% 的 HTTP 响应是 429，但前端同键退避保证所有逻辑请求最终得到业务结果，没有重复、没有系统错误；代价是尾延迟上升、吞吐下降，这是预期的削峰效果。

## 9. 120 并发核销

| 轮次 | 结果 | 判定 |
|---|---|---|
| 第 1 轮：120 个不同店员、不同键、同一张券，经网关 | 1 OK + 119 ALREADY_REDEEMED，系统错误 0，p95 492 ms；数据库 1 行核销、券状态只变一次 | PASS |
| 第 2 轮：同一店员，60 同键 + 60 新键，打两个实例 | 1 OK + 59 同键重放 + 60 ALREADY_REDEEMED；同键重放返回同一 redemptionId，无新增行；第 1 轮胜者用原键重放仍是同一结果 | PASS |
| 第 3 轮（QA 新增）：同一店员同一个键 120 并发，打两个实例 | 1 OK + 119 重放，同一 redemptionId，1 行，redeemed_at 不变，系统错误 0 | PASS（修复 QA-03 后；修复前同类 8 并发出现 6 个 503） |

## 10. 六类 MQ 故障（仅测试 vhost）

| 故障 | 结果 |
|---|---|
| 1 消费者暂停积压：20 受理、RabbitMQ 积压、0 券、结果显示处理中；恢复后 942 ms 收敛 | PASS |
| 2 relay 发布后、XACK 前进程停止，另一实例接管：Stream pending 18 条时重建被 STREAM_DRAINED 阻断（409、epoch 不变，QA 新增）；接管后 969 ms 收敛，恢复检查通过 | PASS（修复测试脚本 QA-06 后） |
| 3 消费者提交数据库后、ACK 前停止，重启后重投：20 券无重复 | PASS |
| 4 发布确认丢失（每 3 条一次）：重复发布被幂等吸收，34.4 s 收敛 | PASS |
| 5 ACK 丢失（每 3 条一次）：已提交消息被重投并吸收，27.3 s 收敛 | PASS |
| 6 测试 vhost 的 MQ 连接中断（清权限 + 关闭该 vhost 连接，共享 broker 不停）：中断期间 20 受理、0 发券、20 留在 Stream；恢复后 3.97 s 收敛 | PASS |

每个故障收敛后都断言：券数 = 受理数、持有人去重、无重复请求、无超卖、无未决、成功事件 = 券数、Redis 剩余 = MySQL 剩余、Stream pending 0、对账 ok。

## 11. Redis 恢复与最终对账

| 场景 | 结果 |
|---|---|
| 转发前 Redis 丢失：新领取 503 并暂停；未填原因 400；提前恢复 409；重建 → epoch 2 仍暂停；丢失请求 404，恢复后用新键重领成功；操作日志记录 | PASS |
| 转发后 Redis 丢失：队列有 ready 时重建被 QUEUE_READY_ZERO 阻断（409）；消化后从 MySQL 发券、重建、恢复，持有人保留 | PASS |
| ready=0 但 unacked=1（QA 新增，消费者持有消息 20 s）：重建被 QUEUE_UNACKED_ZERO、WORKERS_IDLE 阻断（QUEUE_READY_ZERO 本身通过）；消息提交并确认后允许重建/恢复 | PASS |
| 管理员并发提交恢复（QA 新增）：两个实例各 3 次并发重建 → [200,200,409×4]，epoch 1→3（每次成功 +1），库存重建为 7（不是全量 10）；6 次并发恢复 → 1 次 200、5 次 409；之后恰好卖到 10 | PASS |
| 库存失败补偿（QA 新增）：受理后把活动校区改掉，5 个请求被 MySQL 以 CAMPUS_MISMATCH 拒绝；8 个管理员对每条 PENDING 补偿同时点“重试”（两个实例共 40 次）→ 恰好 5 次退还、35 次 409；Redis 回到 10 且只回一次（returned 集合 5 条），MySQL 剩余不变；学生看到失败并可重新领取，之后 Redis = MySQL = 5 | PASS |
| 重建期间的迟到消息（QA 新增，tests/v08/MqTool.java 把 3 条旧纪元消息从测试队列取出，重建到 epoch 2 后再投回）：3 条被停放为 RECONCILING/STALE_EPOCH，不发券不扣库存；管理员 CLOSE（不退还）后重新领取成功，Redis = MySQL = 7 | PASS |
| 全部测试活动对账（实例 b）：21 个活动无 BLOCKING/ERROR、无未处理异常 | PASS |
| 独立账本审计（QA 新增，直接读 SQL + Redis，不走服务的对账器）：总量 450 = 剩余 93 + 发券 357；核销 7 = 核销记录 7（1:1，无重复核销行、无重复券码）；过期未用 1 张不回库存；补偿 DONE 5 = Redis 退还 5；无 PROCESSING / RECONCILING / 未结补偿；每个活动 Redis 剩余 = MySQL 剩余 − 人工关闭数 | PASS（`.local/qa08b/evidence/v08-static/v08-audit.json`） |

## 12. 若依与浏览器

真实浏览器（Edge），独立临时栈：Core 8116、营销 8136、网关 8084、若依 8201（临时库 shv08&lt;hex&gt;a，由 ry_20260417/quartz/admin/admin-v03/v07/v08 初始化，正常 starhub_admin 未触碰）、Redis 16384、学生端 5183 与后台 5184（构建产物 + 本地代理）。21/21 通过，截图在 `.local/qa08b/evidence/browser/`（券码区域已遮盖，未截密码、令牌）。

| 角色 | 检查 | 结果 |
|---|---|---|
| 管理员 | 登录、星集管理菜单（限量活动、对账与异常） | PASS |
| 管理员 | 用对话框新建活动（门店、标题、时间段、券有效期、库存） | PASS |
| 管理员 | 预热（确认框）、MySQL/Redis 库存显示 3/3；1 s 内再次点击被若依防重复提交拦截，库存不变 | PASS（见 QA-09） |
| 管理员 | 库存诊断对话框“未发现问题” | PASS |
| 管理员 | 暂停 → 恢复：只读预检表全部通过，未填原因按钮禁用，填写原因后恢复 | PASS |
| 管理员 | 对账页：只读对账“一致”；异常请求、补偿记录、操作日志（含 PAUSE/RESUME 与原因） | PASS |
| 管理员 | 若依操作日志记录活动命令（限量活动、状态、恢复、对账） | PASS |
| 管理员 | 390px 活动列表可用 | PASS |
| 观察员 | 无活动/对账菜单；接口 403 | PASS |
| 学生 | 登录、市集、搜索（本栈未启动搜索服务，显示 MySQL 降级结果） | PASS |
| 学生 | 活动中心 → 详情 → 立即领取 → 排队 → 领取成功（码已部分隐藏）→ 我的优惠券 → 出示核销码 → 完成（桌面与 390px，无横向溢出） | PASS |
| 学生 | 其他校区看不到该活动；普通学生无核销入口，直接打开被拒 | PASS |
| 商家 | 当前门店、输入带分隔符小写码、预览“可核销”（不显示完整码）、确认核销、历史 1 条 | PASS |
| 商家 | 同码再查询显示已核销、无确认按钮、历史不变；无效码给出错误 | PASS |
| 商家 | 390px 页面可用 | PASS |
| 学生 | 已核销券显示“已核销”、无出示按钮 | PASS |

另外：V0.6 UI（Edge，9 项，含真实 ES 搜索与 390px）与 V0.4 订单页（Edge，买家 390px + 卖家 1280px，预约/取消/成交）由各自脚本对真实后端运行并通过。区分：merchant.spec.ts 的 5 项是接口桩，2 项是实链路；browser-walk 全部是真实后端。

## 13. 问题与修复

| 编号 | 级别 | 版本 | 位置 | 复现 | 实际 | 期望 | 根因 | 修复 | 回归 |
|---|---|---|---|---|---|---|---|---|---|
| QA-03 | P1 | V0.8 | server/marketing/.../Merchants.java `redeem` / `redeemOnce` | 同一店员同一 Idempotency-Key 8 个并发核销打两个实例 | 6 个 503（日志：Deadlock found；EmptyResultDataAccessException 于 stored()）；数据未损坏（仍只有 1 行核销） | 1 次核销 + 其余返回同一结果 | ① INSERT IGNORE 碰到重复键只拿共享锁，多个重放随后 SELECT … FOR UPDATE 升级为排他锁互相死锁；② 事务第一条语句是普通读（成员检查），REPEATABLE READ 快照在等锁之前建立，拿到锁后读不到赢家已提交的核销行 | 键行改为 INSERT … ON DUPLICATE KEY UPDATE（直接排他锁）并放在任何普通读之前，成员检查移到加锁之后；锁冲突/死锁和唯一键冲突最多整体重试 3 次 | marketing 52/52；merchant-check 8 并发 → 1+7 重放；redeem-load 同键 120 并发 → 1+119 重放；全量 test-v08 通过 |
| QA-01 | P1 | V0.6 脚本 | infra/test-v06.ps1 | 运行 test-v06 | V0.8 营销实例未设 MKT_DB_*（默认连正常 starhub_marketing）、用默认 vhost（会消费共享 starhub.marketing.claims）、Core 地址默认 8100 | 只用隔离资源 | 脚本早于 V0.8 的独立营销库 | 建 shv06&lt;hex&gt;m 库与 SELECT/INSERT/UPDATE 账号、测试 vhost、测试 Core 地址，结束删除；Nacos 模式改用独立命名空间与 nacos-check.mjs | 静态 + Nacos 通过，清理核对无残留 |
| QA-02 | P1 | V0.6~V0.8 脚本 | infra/test-v06/v07/v08/test-orders.ps1 取 java.home 行 | 在 5.1 下运行 | `java … 2>&1` 在 Stop 下抛 NativeCommandError，脚本起不来 | 5.1 可运行（文档写明 5.1） | 5.1 把原生 stderr 包装为错误 | 在 Continue 作用域内执行并取字符串 | 四个脚本均实际运行通过 |
| QA-06 | P2 | V0.8 脚本 | tests/v08/recovery-check.mjs `faultConverge` | Fault 2 后收敛检查 | 向已停止的实例 a 发对账请求，status 0，必然失败（该脚本此前从未全量运行） | 向存活实例对账 | 实例 a 在故障中退出且未重启 | 自动选存活实例对账/恢复 | Fault 2 通过 |
| QA-04 | P2 | V0.6 脚本 | test-v06.ps1、test-orders.ps1 | 非 65001 代码页 | 读取含中文 SQL 未指定编码 | 稳定 UTF-8 | 缺 -Encoding UTF8 / $OutputEncoding | 补充 | 通过 |
| QA-05 | P2 | V0.4/V0.5 脚本 | infra/test-orders.ps1 | 用副本 JAR 验收 | 无 -ServerRoot，只能用仓库里的旧 JAR | 可指定 JAR 目录 | 参数缺失 | 新增 -ServerRoot | 同步/异步通过 |
| QA-07 | P2 | 运维脚本 | infra/nacos.ps1（Start-Process -Environment）、nacos-config.ps1（-SkipHttpErrorCheck）、admin-start.ps1（[Convert]::ToHexString、java.home 同 QA-02）、start.ps1 -Nacos、test-nacos.ps1 | 在本机 5.1 运行 | 依赖 PS7 特性，无法运行；test-nacos.ps1 还直接改共享配置 | 5.1 可运行或文档声明需要 PS7 | — | 未修改（超出验收范围，建议 V0.9 前处理）；Nacos 验收改用隔离脚本 | — |
| QA-08 | P3 | 环境 | Claude 运行环境变量 NoDefaultCurrentDirectoryInExePath=1 | native-start.ps1 | 找不到 rabbitmq-server.bat / elasticsearch.bat | — | 运行环境，非项目问题 | 子进程中移除该变量 | — |
| QA-09 | P3 | V0.8 后台 | 若依防重复提交 + campaign 页 | 1 s 内连点两次“预热” | 第二次被拦截，提示“数据正在处理，请勿重复提交 / 操作未完成，请刷新后核对” | 可接受 | 若依 @RepeatSubmit | 不改；真实重复预热幂等已由 V0.7 两实例 12 并发预热覆盖 | — |
| QA-10 | P3 | V0.8 | 恢复预检 | 存在 STALE_EPOCH 停放请求时恢复 | 允许恢复（这些请求不占 Redis/MySQL 名额） | 可接受，但应在文档说明 | 设计选择 | 不改；异常列表仍显示，需人工 CLOSE | — |
| QA-11 | P3 | 部署 | 演示库 | — | 演示 MySQL 只有 starhub_admin、starhub_demo，从未升级到 V0.7/V0.8 | 上线前需要按升级脚本升级 | — | 未执行（禁止直接升级演示库） | 升级脚本已在临时库验证 |

我自己新增的场景在调试中也修过两处（不计入产品问题）：补偿场景里定时补偿器在启动时就把行处理完，管理员重试拿不到 PENDING 行（改为让每条消息多停 3 s）；MqTool 缺 netty 依赖（提取时加上 netty-*.jar）。

测试补强（不是缺陷）：停用店员、过期/他钥 token、同键 120 并发核销、Stream pending 阻断重建、unacked 阻断重建、管理员并发恢复、补偿并发重试、迟到消息、独立账本审计、Nacos 隔离检查、浏览器全链路走查。

## 14. 剩余风险与失败项

- 无失败项。
- QA-07：Nacos 与演示栈启动脚本在 Windows PowerShell 5.1 下不可用，演示环境上线依赖 PS7 或脚本修正。
- QA-11：演示库尚未升级到 V0.7/V0.8，升级需由负责人在演示环境执行并备份。
- 压测数据来自单机，部分轮次与其他验收进程并行（第 6 节已注明），绝对值仅供对比。
- 202 之后 Redis 丢失且尚未转发的请求会丢失（客户端 404 后可重领），这是 V0.8 文档已声明的边界，AOF 只能缩小窗口。
- HS256 → 非对称 JWT 已明确推迟到 V0.9。

## 15. 未运行项与原因

| 项目 | 状态 | 原因 |
|---|---|---|
| infra/test-nacos.ps1 | NOT RUN | 针对演示栈并修改共享 Nacos 配置，且依赖 PS7；已由 tests/v06/nacos-check.mjs 在隔离命名空间/分组中覆盖同等检查 |
| infra/start.ps1、admin-start.ps1 启动演示栈 | NOT RUN | 会初始化/升级正常演示库并轮换密钥，违反约束；且依赖 PS7 |
| 演示库升级到 V0.8 | NOT RUN | 约束禁止；升级脚本已在临时库验证 |
| apps/web 的 coupons.spec.ts、admin-ui.spec.ts、market/search/publish/roles/session.spec.ts | NOT RUN | 这些用例写死演示栈端口（8200、5173/5174）和 .local 下的演示密钥；对应功能已由隔离脚本与 browser-walk 覆盖 |
| browser-walk 中的真实 ES 搜索 | NOT RUN（该栈） | 临时栈未启动搜索服务（显示降级）；真实 ES 搜索 UI 已由 V0.6 UI 检查覆盖 |

## 16. 修改文件清单

仓库内：
- server/marketing/src/main/java/com/starhub/marketing/Merchants.java（QA-03 产品修复）
- infra/test-v06.ps1（QA-01、QA-02、QA-04、Nacos 隔离）
- infra/test-v07.ps1（QA-02）
- infra/test-v08.ps1（QA-02；接入新增恢复场景、独立审计、MqTool 依赖提取与清理）
- infra/test-orders.ps1（QA-02、QA-04、QA-05）
- tests/v06/nacos-check.mjs（新增）
- tests/v08/merchant-check.mjs（停用店员、过期/他钥 token）
- tests/v08/redeem-load.mjs（同键 120 并发第 3 轮、胜者原键重放）
- tests/v08/recovery-check.mjs（pending-check、resume、unacked、concurrent、compensation、late、audit；QA-06）
- tests/v08/MqTool.java（新增，仅允许 shv08 测试 vhost）
- docs/08-v06-v07-v08-acceptance.md（本报告）

仓库外（.local，不入库）：.local/qa08b/ 下的 nacos-qa.ps1、browser-qa.ps1、browser-walk.mjs、serve.mjs、构建副本与证据；.local/acceptance-summary.json。

## 17. 原始日志、JSON 与截图

- 日志：`.local/qa08b/logs/`（mvn-verify.log、mvn-marketing-fix.log、admin-package.log、test-v06-static.log、test-v06-nacos.log、test-orders-sync.log、test-orders-async.log、test-v07-static.log、test-v07-nacos.log、test-v08-static.log、test-v08-nacos.log、browser-qa.log、browser/）
- JSON：`.local/qa08b/evidence/`（v06-static-load.json、v06-nacos-load.json、v07-static-load.json、v07-nacos-load.json、v08-static/v08-claim-load-limited.json、v08-claim-load-unlimited.json、v08-redeem-load.json、v08-audit.json、browser/browser-walk.json）
- 截图：`.local/qa08b/evidence/`（v06-*-desktop/mobile.png、browser/*.png，共 19 张走查截图，券码已遮盖）

## 18. 临时资源清理

- 每个脚本在 finally 中删除自己的 shv06/shv07/shv08/shtrade 库、账号、vhost、测试 ES 索引、Nacos 命名空间与状态文件，并清除进程内密钥变量；每轮后用 root 查询核对无残留。
- 机器重启中断的一轮留下 shv0864f96cd9f039433c（库、m 库、两个账号、vhost、lib 目录、状态文件），重启后逐项删除并核对。
- 停止前核对（`.local/qa08b/env-after.txt`）：MySQL 13306 只有 starhub_demo、starhub_admin，测试账号 0；RabbitMQ 只有 “/”，其 6 个队列 ready/unacked 全 0；ES 两个原索引各 15 条，别名 starhub-listings 指向原索引；Nacos 只有 public，共享配置仍为 starhub.search.limit=100；.local 下无 shv*/shtrade* 文件。
- 然后停止我启动的 RabbitMQ（rabbitmqctl shutdown，以及它带起的 epmd）、ES、Nacos、MySQL 13306（mysqladmin shutdown）。临时 Vite 5173 已随机器重启消失。监听端口回到基线，用户自己的 MySQL80（3306/33060）未动。

## 19. 正常环境是否变化

- 未修改正常开发库业务数据：演示 MySQL 只读取过库列表；starhub_admin、starhub_demo 未写入；不存在 starhub_marketing，未创建。
- 未清空正常 Redis（16379 全程未运行，所有测试用独立 Redis 16380~16384）。
- 未覆盖正常 ES 索引：starhub-listings-ac527ab5…（别名 starhub-listings）与 starhub-listings-e091b68a… 与基线一致。
- RabbitMQ 只有默认 vhost “/”，其队列与基线一致；从未停止 broker（连接中断只针对测试 vhost）。
- Nacos 只剩 public 命名空间，共享配置 starhub.search.limit=100 未改。
- 未关闭用户原有的 Java/前端进程；未上传 OSS；未提交、推送 Git，未打标签。
- 详细核对输出见 `.local/acceptance-summary.json` 的 cleanup 字段。

## 20. 是否建议进入 V0.9

建议进入 V0.9，前提是 Codex 复核并接受 QA-03 的产品修复（Merchants.java）。V0.6~V0.8 的验收项在修复后全部实际运行通过，没有 FAIL；NOT RUN 项均因安全约束或演示栈依赖，并已有隔离等价覆盖。进入 V0.9 前建议先处理 QA-07（启动脚本 PS 5.1 兼容）并安排演示库升级（QA-11）。
