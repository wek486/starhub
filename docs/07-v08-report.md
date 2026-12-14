# StarHub V0.8 开发报告（Claude Code）

日期：2026-12-13。依据 docs/06-v08-claude.md。我没有提交 Git、没有推送、没有打标签。所有构建和测试都在临时副本里进行，没有覆盖演示栈正在使用的 JAR。我没有读取 .local 下的任何凭据。凡是需要凭据、需要启动真实服务、需要改演示库或需要中断中间件的验收，都留给 Codex 执行，命令在第 11 节。

## 1. 完成的功能

- **门店核销（最小可用）**
  - 店员用自己的星集账号登录；核销权限只来自 shop_member 表。演示数据：student3 是湖畔咖啡（校区 1）的店员，student2 是松林书屋（校区 2）的店员，student1 是普通学生。
  - 学生端新增“门店核销”页面（#merchant），桌面和 390px 宽度都能用。流程是：选门店，输入券码（忽略大小写、空格和连字符），查询预览，确认核销，下面是最近核销记录。
  - 确认核销时带 Idempotency-Key 并保存在 sessionStorage。遇到 429 会倒计时后用同一个键自动重试；超时或 5xx 时提示“结果未知”，点“重试确认”仍用同一个键。
  - 不是店员的账号看不到入口，直接打开页面会显示“没有核销权限”。
- **学生券**
  - 券列表显示门店、门店时区下的有效期和状态（可用、已核销、已过期），券码部分隐藏为 AB••••••••YZ。
  - 点“出示核销码”时，单独调用一个只有券主人能用的接口取完整券码，全屏按 4-4-4 分组显示，提示一次有效。
  - 领取结果页同样只显示部分隐藏的券码。
- **核销接口**：POST /api/v1/merchant/vouchers/redeem。幂等规则：同键同内容返回原结果；同键不同内容返回 409 KEY_REUSED；不同键并发时最多一次状态变化。权限、门店、有效期、状态检查和条件更新都在一个 MySQL 事务里完成，核销记录写入失败时整体回滚。时间按 UTC 存储，按门店时区显示。活动结束后、券仍有效时可以核销。核销和过期都不退库存。
- **一致性**
  - 只读对账，定时和手动两种触发方式。
  - 异常分为可安全重试、暂缓、需人工核实三类，只能逐条处置，每次都要填原因并写操作日志。
  - 补偿防重：行锁加 Lua 去重。
  - 带纪元的安全恢复：恢复前检查覆盖未确认消息、Stream 未投递和待处理、处理中请求、待补偿；统计读不到时阻断；检查和执行在同一把锁和同一个事务内；重建前的迟到消息被隔离；重建后保持暂停，检查通过后才能恢复。
  - 202 之后 Redis 丢失的边界写进了 README。
- **若依后台**
  - 新增“对账与异常”页（菜单 9007/9008）：立即对账、历史、差额拆解、异常列表与处置、补偿查询、操作日志。
  - “限量活动”页的恢复受理和安全恢复会先展示服务端检查清单，并要求填写原因。
  - 没有一键清空。
- **网关限流**
  - 维度：用户、IP、活动，以及核销接口的店员和 IP；门店维度在营销服务内计数。
  - 实现：Redis Lua 多规则原子令牌桶，多个网关实例共享状态。
  - 超限返回 429，带 Retry-After 和统一响应体。规则可配置。
  - 可信代理和 Redis 故障时的三种模式（local、open、closed）写进了 README。
- **测试与工具**
  - 真实 Maven verify：111 个测试全部通过。
  - 隔离验收脚本 infra/test-v08.ps1。
  - 压测与故障程序 tests/v08/*.mjs。
  - Playwright 用例 merchant.spec.ts，同时更新了 coupons.spec.ts。
- **文档**：README 的 V0.8 章节包含架构图、核销时序图、对账与补偿流程图、5 分钟演示脚本和发布说明，建议标签为 v0.8.0-demo，由 Codex 创建。
- **HS256**：评估后决定本版不迁移，理由和 V0.9 计划见第 12 和 13 节。

## 2. 新增与修改的文件

新增：

- server/marketing：Recovery.java、OpsLog.java、Anomalies.java、Reconciler.java、Faults.java、Merchants.java、MerchantController.java、ShopLimiter.java、lua/release.lua
- server/marketing 测试：TestDb.java、TestRedis.java、MerchantsTest.java、ReconcilerTest.java、RecoveryRedisTest.java、MarketingContextTest.java、ShopLimiterRedisTest.java
- server/gateway：ratelimit/RateLimitProperties.java、RateLimiter.java、RateLimitFilter.java、RateLimitConfiguration.java；测试 RateLimiterTest.java、RateLimiterRedisTest.java、GatewayContextTest.java
- admin（若依）：MarketingProxy.java、ReconcileController.java
- apps/web：src/Merchant.vue、src/merchant.css、tests/merchant.spec.ts
- apps/admin-web：src/views/starhub/reconcile/index.vue
- infra：marketing-v08.sql、admin-v08.sql、test-v08.ps1
- tests/v08：marketing-v07-baseline.sql（冻结的 V0.7 结构，用于升级比对）、lib.mjs、merchant-check.mjs、claim-load.mjs、redeem-load.mjs、recovery-check.mjs
- docs/07-v08-report.md（本文件）

修改：

- server/marketing：Reservations、StreamRelay（事件带纪元，schema 2）、ClaimQueue（QueueStats）、ClaimWorker（纪元隔离、心跳标记、SecureRandom 券码、停止时先等线程结束再删除标记）、Campaigns（纪元；预热 SQL 改为可移植的 CASE WHEN）、Compensator、CampaignAdminController、ClaimService（部分隐藏券码、状态、出示接口、LOST_RETRY）、MarketingController、MarketingGuard（/api/v1/merchant/ 需要登录）、application.yml、lua/claim.lua、lua/warmup.lua、lua/rebuild.lua（重写）
- server/marketing 测试：ClaimWorkerTest、ReservationsRedisTest、MarketingGuardTest
- server/gateway：pom.xml（spring-boot-starter-data-redis 和测试依赖）、application.yml（Redis、merchant 路由、限流规则）
- admin：CampaignController（改用 MarketingProxy；resume/rebuild 带原因；新增 preflight）
- apps/web：src/auth.ts（错误对象带 status 与 retryAfter）、vite.config.ts（端口和网关地址可由环境变量指定，xfwd）、src/Coupons.vue、src/coupons.css、src/Market.vue（入口与路由）、playwright.config.ts（STARHUB_WEB_URL）、tests/coupons.spec.ts（改为部分隐藏券码，加出示核销码）
- apps/admin-web：src/views/starhub/campaign/index.vue（检查清单与原因对话框）
- infra：marketing.sql（V0.8 全新初始化）、db.ps1（执行 marketing-v08.sql）、admin-start.ps1（执行 admin-v08.sql）、test-v07.ps1 和 test-v06.ps1（网关改连各自的测试 Redis，并关闭限流以保持原有口径）
- tests/v07/claim-check.mjs：接受部分隐藏的券码；resume/rebuild 带原因
- README.md

.impeccable/hook.cache.json 也是本次运行期间变化的，但不是我写的，我没有动它。

## 3. 数据库结构与升级

- 全新安装执行 infra/marketing.sql，已经是 V0.8 结构。已有库由 db.ps1 依次执行 marketing.sql（CREATE TABLE IF NOT EXISTS 只会补上新表）和 marketing-v08.sql（每一步先查 information_schema 再执行，可以重复跑）。
- 新增的表：
  - shop_member：(shop_id, user_id) 唯一，有角色和状态的检查约束。
  - voucher_redemption：voucher_id 唯一，key_hash NOT NULL。
  - redeem_key：主键 (staff_user_id, key_hash)，只存哈希。
  - reconcile_run：对账快照。
  - ops_action：管理员操作日志。
- 新增的列：
  - campaign.epoch INT NOT NULL DEFAULT 1：V0.7 的活动按第 1 代处理。
  - claim_request.epoch INT NULL：V0.7 的记录为 NULL。
  - claim_compensation.note。
- 约束和索引：补偿状态的检查约束换成 ck_compensation_state_v8（PENDING、DONE、VERIFY、HELD、RESOLVED）；新增索引 idx_voucher_campaign_state 和 idx_compensation_campaign。
- 营销库账号仍然只有 SELECT、INSERT、UPDATE 权限，V0.8 代码里没有任何 DELETE。
- 升级比对：test-v08.ps1 先用 V0.7 基线建库并写入一批 V0.7 数据，然后执行两轮升级。之后比较它和全新 V0.8 库的列、索引和检查约束，要求完全一致，并断言原有券、券码和 VERIFY 补偿记录都还在，epoch 为 1。这一步尚未实际执行，见第 10 节。
- 回滚：换回 V0.7 的 JAR 即可。新表和新列 V0.7 不读也不写。

## 4. 核销事务设计

Merchants.redeem 在一个 TransactionTemplate 事务里依次执行以下步骤。

1. 再次检查店员身份（控制器在事务外已经检查过一次，并完成了门店限流）。
2. 执行 INSERT IGNORE redeem_key(staff, sha256(key), sha256(shopId|code), outcome='PENDING')，再 SELECT … FOR UPDATE 锁住这一行。同一个店员用同一个键的并发请求会在这里排队。
3. 根据这一行的内容分别处理：
   - request_hash 不同：返回 409 KEY_REUSED。
   - 已经有 redemption_id：返回原结果（200，replayed=true）。
   - 已经存了拒绝结果：原样重放。
4. 单独锁住券这一行（SELECT voucher … FOR UPDATE），然后不加锁读取活动的门店和标题。
   - 券不存在或属于其他门店：返回 404 NOT_FOUND，两种情况的消息相同。
   - 已核销：返回 409 ALREADY_REDEEMED，并把这个结果存入 redeem_key。
   - 已过期（按 UTC_TIMESTAMP 判断）：返回 409 EXPIRED，同样存入 redeem_key。
5. 执行 UPDATE voucher SET state='REDEEMED', redeemed_at=UTC WHERE id=? AND state='ISSUED'，再 INSERT voucher_redemption，然后把 redeem_key 更新为 REDEEMED 和 redemption_id。

任何一步抛出异常，整个事务都会回滚。故障注入 fail-redemption 会让核销记录的 key_hash 为 NULL，触发真实的 NOT NULL 约束失败。如果两个不同的键恰好同时插入新行，引发 DuplicateKeyException，会整体重试一次。输出时间用门店时区格式化，格式为 yyyy-MM-dd HH:mm:ss。

## 5. 防止重复核销

防线从外到内依次是：

1. 网关按店员和 IP 限流，营销服务按门店限流。
2. 店员身份与门店检查。
3. 幂等键行锁：同一个键无论并发多少，只会有一个原始结果。
4. 券行锁加带状态条件的 UPDATE：不同的键最多只有一个能把状态从 ISSUED 改成 REDEEMED。
5. voucher_redemption.voucher_id 唯一键。

实测结果：

- MerchantsTest：100 个店员线程同时核销同一张券，结果是 1 次成功、99 次 ALREADY_REDEEMED，只写入 1 条核销记录。同键并发和换键并发都有覆盖；故障注入时整体回滚，之后用同一个键重试只成功一次。（H2 MySQL 模式，真实事务。）
- MarketingContextTest：启动完整的营销应用，经 HTTP 走一遍核销流程。
- 隔离验收里的 redeem-load.mjs 会在真实 MySQL 上让 120 个不同的店员经网关核销同一张券，另外让同一个店员用 60 个同键请求加 60 个新键请求同时打到两个实例。这一项尚未执行。

## 6. 对账

- Reconciler 只读，同时读取 MySQL 账本、Redis（meta、stock、users、reqs、released、epoch）、Stream（长度、待处理、未投递）、队列（ready，以及 unacked：有管理 API 时读管理 API，没有时为 null）和消费者心跳。
- 每个请求按 requestId 去重后分类：已结算、处理中（在宽限期内）、孤儿占位、待补偿、待核实、暂缓、对账中、过期映射、持有人不一致、仅 MySQL 有的持有人。
- 差额 = MySQL 剩余 − Redis 余量。它应该等于“处理中 + 孤儿 + 待补偿 + 待核实/暂缓 + 对账中 + 过期映射 + 已释放未退还 − 仅 MySQL 有的持有人”。等式不成立时报 UNEXPLAINED_DIFF（BLOCKING）。
- 其他检查：
  - BLOCKING：DB_BALANCE（剩余 + 已发 = 总量）、REDIS_INTERNAL（余量 + 占位 + 已释放 = 总量）、REDIS_OVERSTATED、EPOCH_MISMATCH、REDIS_KEYS_MISSING。
  - ERROR：VOUCHER_STATE、REDEMPTION_MISMATCH、DUPLICATE_HOLDER、ORPHAN。
  - WARN：STALE_MAPPING、NEEDS_VERIFY、RECONCILING。
- 报告包含 total、remaining、issued、redeemed、expiredUnredeemed、available、处理中、待补偿、Redis 余量和差额拆解。
- 共享队列的数字都标注“由全部活动共享，不能归属到本活动”。
- 定时对账每 60 秒运行一次，范围是已预热、且结束不超过 1 天的活动。每个活动每轮用 Redis 锁保证只有一个实例在算。只有问题集合变化时，或者每隔 10 分钟，才写一次快照。手动对账每次都写快照，并记录操作人。

## 7. 补偿与恢复

- **补偿**：Compensator.once 对一条 PENDING 补偿执行 FOR UPDATE SKIP LOCKED。它先确认请求是 FAILED 并且没有发券，再调用 compensate.lua；Lua 用 returned 集合去重，所以同一个请求最多退一次名额。新增的 RecoveryRedisTest.duplicateCompensationRunsReturnEachPlaceExactlyOnce 中，两个补偿器实例跑 8 个线程，再加 4 个管理员“重试”线程，同时抢同一批 30 条补偿。结果 Redis 余量恰好增加 30，30 条全部变为 DONE，对账没有 BLOCKING 或 ERROR。
- **人工处置**（Anomalies，每次都必须填原因并写 ops_action）：
  - RETRY：RETRY_EXHAUSTED 的请求重新投给消费者，PENDING 补偿再跑一次，孤儿占位按原 requestId 补投。
  - RETURN：只适用于 VERIFY 或 HELD。要求请求是 FAILED、没有发券，并且退还后 Redis 余量不超过 MySQL 剩余，否则返回 409。
  - CLOSE：旧纪元的请求关闭为 FAILED/MANUAL_CLOSED；其他情况调用 release.lua 释放映射，不退名额。
  - HOLD：VERIFY 转为 HELD。
- **恢复**（Recovery）：preflight 只读。rebuild 和 resume 在 Redis 恢复锁（SET NX，60 秒，用令牌比较后释放）和数据库事务内重新执行全部检查，之后才动手。这样修补了 V0.7 的恢复漏洞：

  | V0.7 的问题 | V0.8 的处理 |
  |---|---|
  | 只看 ready | 同时检查 unacked（管理 API，或消费者 BUSY/IDLE 心跳）和消费者是否空闲 |
  | Stream 未读、未确认 | STREAM_DRAINED 检查；rebuild.lua 在脚本内原子地再查一次 |
  | 处理中、对账中、待补偿的请求 | NO_OPEN_CLAIMS 和 NO_PENDING_COMPENSATION 检查 |
  | 统计读不到 | PIPELINE_READABLE 检查；ready 小于 0 视为未知，阻断 |
  | 检查和执行之间的竞争 | 同一把锁、同一个事务，执行前再检查 |
  | 迟到的旧消息 | 纪元加 1；消费者扣库存的条件是 epoch<=?，旧纪元消息转为 RECONCILING/STALE_EPOCH，不会发券 |
  | 重建后直接恢复受理 | 重建后保持 REBUILT 暂停；恢复前必须通过 KEYS_PRESENT、EPOCH_MATCH 和 RECONCILED |

  Redis 里还有 PROCESSING、但 MySQL 没有记录的请求，在重建时标记为 LOST，学生端显示 LOST_RETRY，可以换新键重新领取。
- **202 之后 Redis 丢失的边界**：已经转发到 RabbitMQ 的请求照常发券；还没转发的请求只存在于 Redis，丢失后没有扣 MySQL 库存，学生查询得到 404 或 LOST_RETRY，可以重新领取。AOF everysec 能把窗口缩小到大约 1 秒，但不能消除。recovery-check.mjs 的 lost-* 和 queued-* 两组场景在真实中间件上覆盖这两种情况，尚未执行。

## 8. 限流算法与配置

- **网关**（RateLimitFilter，GlobalFilter，order -200）
  1. 按方法和路径模板匹配规则。
  2. 确定维度：
     - 用户：取令牌里未验签的 sid/sub，再用 Redis 中 Core 的 starhub:v2:sid:{sid} 核对 uid 是否一致，结果缓存 30 秒；不一致或会话不存在时退回 IP。
     - IP：只有 TCP 对端地址在可信代理列表里，才读取 X-Forwarded-For，取最右侧第一个不可信地址。IP 只接受 IPv4 或 IPv6 字面量，不做 DNS 解析。
     - 活动：取路径变量。
  3. 一次 Lua 调用（BUCKETS）检查所有命中规则：时间取 Redis TIME，每个桶的令牌按 capacity 和 rate 补充，全部够用才一起扣，否则全部不扣，并返回最长的等待时间。键为 starhub:rl:{gw}:<rule>:<key>，带 TTL。
  4. 超限返回 429，Retry-After 为秒数并向上取整，响应体为 {code:429, message, data:{reason:RATE_LIMITED, rule, retryAfterMs}, requestId}。
  5. Redis 超时（200 ms）或出错时：local 模式改用本实例内存里同样规则的令牌桶，并在响应头加 X-RateLimit-Mode: degraded；open 全部放行；closed 返回 503。
  6. 规则在 application.yml 的 starhub.ratelimit.rules 中，默认值见 README。
- **门店**（ShopLimiter）：在确认店员身份之后，用 Redis 固定窗口（INCR + PEXPIRE）计数，默认每秒 30 次。Redis 故障时默认放行，因为正确性由事务保证。test-v08 中把它调到 200，以便 120 个请求真正同时进入事务。
- **前端**：收到 429 后按 Retry-After 加随机抖动等待，并沿用同一个 Idempotency-Key。领取最多自动重试 3 次，核销按钮会倒计时后自动重试。

## 9. 实际运行过的测试（真实结果）

所有 Maven 命令都在临时副本 本机临时目录（%TEMP% 下的 v08 副本） 中执行，避免占用演示栈的 JAR。使用 JDK 25、Maven 离线模式，没有使用自写的 JUnit 替身。

| 检查 | 结果 |
|---|---|
| mvn -B -ntp -o verify（全部模块） | BUILD SUCCESS，111 个测试，0 失败、0 错误、0 跳过 |
| 其中营销模块 | 52 个：CampaignRules 3、ClaimWorker 8、MarketingContext 2、MarketingGuard 3、Merchants 9、Reconciler 6、RecoveryRedis 5、ReservationsRedis 12、ShopLimiterRedis 4 |
| 其中网关模块 | 12 个：RateLimiter 6、RateLimiterRedis 5（两个实例并发 200 个请求、共享 50 个令牌，恰好放行 50；伪造会话；三种故障模式；429 响应体）、GatewayContext 1（启动完整网关 + 测试 Redis + 桩上游） |
| 其余模块 | core 40、search 6、common 1，都是原有测试，全部通过（V0.7 基线为 67 个） |
| 若依 mvn -o -q -pl ruoyi-admin -am compile（副本） | 成功，新增 MarketingProxy 和 ReconcileController 编译通过（若依没有单元测试） |
| apps/web：vue-tsc --noEmit；vite build 到临时目录 | 0 个错误；构建成功 |
| apps/admin-web：vite build 到临时目录 | 成功，reconcile 和 campaign 页面的代码块已生成 |
| Playwright tests/merchant.spec.ts，STARHUB_UI_STUB=1，Edge | 5 个通过，2 个实链路用例按设计跳过。运行环境是我临时起在 5191 端口的 Vite（网关指向不存在的端口），用测试内的接口桩。覆盖：店员查询，429 后同键退避再核销成功（断言两次请求的键相同）；学生券三种状态、部分隐藏、出示核销码；普通学生没有入口、被拒绝；桌面和 390px 都没有横向滚动。390px 截图我逐张检查过，并修正了一处卡片挤压。测试结束后已停止这个 Vite 进程 |
| npx playwright test --list | 8 个文件，30 个用例，全部能解析 |
| PowerShell 5.1 语法解析 | test-v08、test-v07、test-v06、admin-start 都是 0 个错误 |
| node --check | tests/v07、tests/v08 全部通过；另外用脚本核对了每个 import 都在 lib.mjs 中导出；lib.mjs 在 test-v08.ps1 之外运行会拒绝执行 |

**事故（如实报告）**：MarketingContextTest 第一次运行时，我用了 SpringApplicationBuilder.properties()，它设置的是最低优先级的默认属性，于是 application.yml 生效了。测试应用在 127.0.0.1:8130（演示营销端口，当时没有被占用）上运行了约 10 秒：

- 它用 starhub_mkt 无密码尝试连接演示 MySQL，被拒绝，所以数据库没有受到任何影响。
- 它读了演示 Redis 中的会话（只读）。
- 它的消费者心跳往演示 Redis 写了一个原本不存在的哈希字段：starhub:mkt:workers 中的“小小:8130”。

处理经过：

- 我立刻用 HDEL 删除了这个字段（返回 1）。之后检查 EXISTS 为 0，在全量 verify 之后再次确认为 0，starhub:rl:* 键的数量也为 0。
- 修复测试：改为命令行参数传入配置，并在测试里断言数据源、Redis 端口不是 16379、服务端口不是 8130、RabbitMQ 端口为 1。
- 修复代码：ClaimWorker.stop 改为先等工作线程结束再删除心跳，避免删除后又被写回。

## 10. 没有运行的测试及原因

- **infra/test-v08.ps1 全量**：需要读取 .local/db.key（root），会创建临时库和账号，启动 Core、两个营销实例、网关和 Vite，并对 RabbitMQ 虚拟主机做连接中断。按约定交给 Codex。因此以下各项都还没有在真实 MySQL、RabbitMQ、Redis 上跑过，不能视为通过：
  - 升级比对。
  - 功能检查：merchant-check。
  - 浏览器实链路用例。
  - 1000×4 抢 100 张，限流开和关各一次。
  - 120 人并发核销。
  - 6 类消息故障。
  - 2 种 Redis 丢失恢复。
  - 核销回滚。
  - 最终对账和日志券码扫描。
- **test-v07.ps1 / test-v06.ps1 回归（用 V0.8 的 JAR）**：原因同上。我已经把这两个脚本中的网关改为连接各自的测试 Redis 并关闭限流，否则 V0.8 网关会默认连接演示 Redis 16379，并对单 IP 压测返回 429。
- **演示栈升级**：在 starhub_marketing 上执行 db.ps1，会改演示库的结构（只加表和列，不改数据）。是否在演示库上执行由 Codex 或用户决定。
- **若依运行时**：菜单、权限码、@Log 写操作日志、页面实际调用，都需要启动若依，交给 Codex。
- **Playwright 实链路**：coupons.spec.ts（STARHUB_WRITE_TEST=1）和 merchant.spec.ts 的实链路用例需要 .local 中的密码，并会在演示库写入数据，交给 Codex。
- **Nacos 模式**：test-v08.ps1 -Nacos 尚未运行。
- **其他**：Redis AOF、跨机器部署、真实反向代理下的 X-Forwarded-For，都没有测试。

## 11. 给 Codex 的验收命令

都在仓库根目录用 PowerShell 执行。先确认 MySQL 13306 和 RabbitMQ 5673 已经启动。

~~~powershell
# 1. 单元与集成测试（会启动临时 redis-server，从不连接 16379；演示栈占用 JAR 时请在副本中执行）
mvn -B -ntp -f server/pom.xml verify
#    预期：BUILD SUCCESS，111 个测试，0 失败

# 2. 打包 JAR（演示服务在运行时，可以复制 server 到别处再打包，然后用 -ServerRoot 指过去）
mvn -B -ntp -f server/pom.xml -DskipTests package

# 3. V0.8 隔离验收（约 15～25 分钟）
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v08.ps1 -ServerRoot server
#    预期：每一步打印 ✓，最后打印 "V0.8 isolated acceptance finished." 和摘要；退出码 0
#    报告：.local/v08-claim-load-limited.json、.local/v08-claim-load-unlimited.json、.local/v08-redeem-load.json
#    失败时：.local/v08-diagnostics.txt 和 .local/v08-*.log；临时库、账号、vhost、Redis 和进程都会清理

# 4. V0.7、V0.6 回归（使用 V0.8 的 JAR）
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1 -ServerRoot server
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v06.ps1 -ServerRoot server

# 5. 演示栈（会升级演示营销库的结构，并写入若依菜单 9007/9008）
./infra/stop.ps1; ./infra/start.ps1 -Build; ./infra/admin-start.ps1
npm --prefix apps/web test
$env:STARHUB_WRITE_TEST='1'; $env:STARHUB_V08_LIVE='1'; npm --prefix apps/web test -- tests/coupons.spec.ts tests/merchant.spec.ts
~~~

验收标准：

- **test-v08**
  - 升级比对：没有任何差异；V0.7 数据保留，结果为 1,NULL,ABCDEFGH2345,ISSUED,VERIFY。
  - 功能检查：merchant-check 全部 ✓。
  - Playwright：7 个用例全部通过。
  - 两次领取压测都满足：系统错误 0、无超卖、无重复、券数等于受理人数、Redis 余量等于 MySQL 剩余、对账 ok。限流关闭时 429 为 0；限流开启时 429 单独计数，不计入错误。
  - 核销压测：第 1 轮恰好 1 次成功，其余 119 次为 ALREADY_REDEEMED；第 2 轮只有 1 次状态变化，同键的所有回应一致。
  - 6 类故障都收敛，confirm-lost 和 ack-lost 的注入次数都大于 0。
  - Redis 丢失（转发前）：恢复后丢失的请求返回 404，换新键可以重新领取。
  - Redis 丢失（转发后）：积压未消化时，恢复前检查失败在 QUEUE_READY_ZERO，重建返回 409；消化之后可以重建和恢复。
  - 核销回滚：先回滚，再用同一个键成功。
  - 收尾：所有活动对账没有 BLOCKING 或 ERROR，日志中没有完整券码。
- **若依**：admin 可以看到“对账与异常”页；observer 看不到；恢复受理和安全恢复会先显示检查清单，必须填写原因；sys_oper_log 和 ops_action 都有记录。
- **浏览器**：店员页在 390px 下可用；完整券码只在“出示核销码”中出现。

## 12. 风险与建议

1. **HS256 对称密钥（未迁移）**：营销服务和 Core 都持有签名密钥，营销服务一旦泄露就可以伪造任意用户。迁移到非对称签名需要同时改登录、刷新轮换、设备列表、退出、网关和营销验签，还要设计新旧令牌的过渡期，风险超出本版。缓解措施：网关只把 sid 当线索，并到会话表核对；营销服务每次核对会话；核销权限只来自 shop_member。
2. **Redis 丢失窗口**：202 之后到 Stream 转发之前，请求只存在于 Redis。建议生产开启 AOF everysec，并对 Redis 做主从和持久化监控。
3. **限流依赖可信代理配置**：如果部署在负载均衡后面，却没有把它加入 STARHUB_TRUSTED_PROXIES，所有用户会共用一个 IP 桶；如果误把不可信地址配进去，客户端就能伪造 IP。
4. **unacked 推断**：没有配置管理 API 时，unacked 靠消费者心跳推断。消费者如果卡死但心跳没过期，可能误判；有过期时间兜底，建议生产配置 STARHUB_RABBIT_MANAGEMENT_URL。
5. **共享队列**：所有活动共用一个队列，恢复前检查是按全局判断的，其他活动的积压也会阻止本活动重建。这是安全方向的取舍。
6. **门店限流默认放行**：Redis 故障时不做门店级限制，靠网关的店员和 IP 维度兜底。
7. **对账成本**：每次对账会读取一个活动的全部请求。活动特别大（10 万级）时，建议改为增量对账。
8. **不建议在演示库上运行 test-v07 或 test-v08**：脚本本身已经隔离，但演示栈运行时请用 -ServerRoot 指向副本，避免 JAR 被占用。

## 13. 留给 V0.9

- JWT 改用 RS256 或 ES256：Core 持有私钥并公开 JWKS，带 kid 轮换；过渡期同时接受旧 HS256 令牌，持续一个刷新周期后下线。
- 店员管理后台：邀请、停用、角色；核销撤销需要审批和审计。
- 核销码改为一次性动态二维码，例如 TOTP 或短时签名令牌，减少截图转发。
- 增量对账和大活动分片。告警接入（BLOCKING 时通知值班人员）。
- 配置 RabbitMQ 管理 API，并在恢复前检查中加入 consumer_utilisation。
- 网关规则热更新（Nacos 配置），并按路由导出限流指标。
- 补一个 Redis 宕机演练脚本（AOF 开启和关闭两种情况的对比）。

## 14. 5 分钟演示流程

1. **0:00**：student1 登录，进入“限量领券”，打开一个活动点“立即领取”。页面先显示“已受理，正在发券”，再显示“领取成功，券已到账”，券码部分隐藏。
2. **0:40**：进入“我的优惠券”，展示“可用”标签和门店时间下的有效期；点“出示核销码”，全屏显示 4-4-4 分组的券码。
3. **1:20**：退出，用 student3 登录，进入“门店核销”，输入券码查询，显示“可核销”，点“确认核销”，显示“核销成功”，最近核销中出现部分隐藏的券码。再次确认会显示“该券已核销，不能重复核销”。
4. **2:10**：student2（松林书屋）输入同一个码，显示“券码无效或不属于本店”；student1 打开 #merchant，显示“没有核销权限”。
5. **2:40**：若依中打开“对账与异常”，点“立即对账”，结果一致。讲解差额拆解，以及“队列由全部活动共享”的标注。
6. **3:20**：在“限量活动”中先暂停，再点“安全恢复”。检查清单全部通过，填写原因后执行，纪元加 1，活动保持暂停；再执行恢复受理的检查并恢复。“操作日志”中出现 REBUILD 和 RESUME 两条记录。
7. **4:20**：打开 .local/v08-claim-load-limited.json 和 v08-claim-load-unlimited.json，对比吞吐、P50/P95/P99、429 数量、系统错误数、发券数，以及 HTTP 受理延迟和实际发券延迟。
