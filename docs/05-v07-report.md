# V0.7 开发报告（交 Codex 复核与验收）

开发：Claude Code（子代理）。未提交 Git、未推送。没有启动或停止任何服务，没有操作演示库、Redis 16379、ES、OSS，也没有读取 .local 下的密钥。设计细节、接口、键设计与时序图见 README 的“V0.7 校园商家限量抢券”一节，本文只汇总交付和测试事实。

## 1. 完成的功能

- 营销服务独立库 starhub_marketing 与最小权限账号 starhub_mkt（SELECT/INSERT/UPDATE），6 张表，UTC 时间，不跨库写 Core/若依。
- 若依“限量活动”：新建/编辑草稿（版本号乐观锁）、预热、暂停、恢复受理、安全恢复、诊断；权限码、若依操作日志 + 营销库审计事件；浏览器不持有内部密钥；两家演示商家（校区 1、2）。
- Redis 预热（Lua，幂等，并发预热只生效一次，键丢失后拒绝盲目预热）。
- 领取 Lua：资格、校区、Redis TIME 时间窗、暂停、库存、每人一次、同键复用，拒绝路径零写入，第一次写是 XADD。
- Redis Stream（消费组 relay）可靠转发到 RabbitMQ（持久化、mandatory、publisher confirm，确认后才 XACK；自身 pending 重发；XCLAIM 接管其他实例的超时 pending）。
- 消费者异步发券：MySQL 事务 + 唯一约束 + 行锁 + remaining>0，提交后才 ACK；重复消息复用原结果；异常分类（FAILED + 补偿退回名额 / VERIFY 人工复核 / RECONCILING / invalid 队列）。
- 学生端：活动中心、详情、领取结果、我的优惠券；桌面与 390 宽；服务端时间校准倒计时、防重复点击、超时提示并用同一键重试、1/2/4 秒退避轮询并设上限、离开页面停止、202 不显示为成功。
- Gateway 原有 marketing 路由（order -1，剥离身份头）复用；Nacos 模式下营销服务通过 OpenFeign + LoadBalancer 找 Core。
- 隔离验收脚本 infra/test-v07.ps1 + tests/v07/*.mjs；Playwright 用例 apps/web/tests/coupons.spec.ts。

## 2. 新增与修改的文件

新增：
- infra/marketing.sql、infra/admin-v07.sql、infra/test-v07.ps1
- server/common/common-base/src/main/java/com/starhub/common/EventPublisher.java
- server/marketing/src/main/java/com/starhub/marketing/：ApiErrors、CampaignAdminController、Campaigns、CampusLookup、ClaimQueue、ClaimService、ClaimWorker、Compensator、CoreClient、Reservations、StreamRelay
- server/marketing/src/main/resources/lua/：claim.lua、warmup.lua、compensate.lua、rebuild.lua
- server/marketing/src/test/java/com/starhub/marketing/：ReservationsRedisTest、ClaimWorkerTest、CampaignRulesTest、H2Clock
- admin/ruoyi-admin/src/main/java/com/ruoyi/starhub/CampaignController.java
- apps/admin-web/src/views/starhub/campaign/index.vue
- apps/web/src/Coupons.vue、apps/web/src/coupons.css、apps/web/tests/coupons.spec.ts
- tests/v07/lib.mjs、tests/v07/claim-check.mjs、tests/v07/claim-load.mjs
- docs/05-v07-report.md（本文）

修改：
- server/marketing/pom.xml（openfeign、loadbalancer、jdbc、mysql-connector-j、h2 测试）
- server/marketing/src/main/java/com/starhub/marketing/MarketingApplication.java、MarketingController.java、MarketingGuard.java（内部接口鉴权，V0.6 原有逻辑保留）
- server/marketing/src/main/resources/application.yml、application-nacos.yml
- server/marketing/src/test/java/com/starhub/marketing/MarketingGuardTest.java（新增用例，原用例保留）
- infra/db.ps1、infra/start.ps1、infra/admin-start.ps1（只追加 V0.7 的迁移、环境变量和菜单）
- apps/web/src/Market.vue（入口与路由）、apps/web/src/auth.ts（错误对象携带 data）
- README.md（标题改 V0.7，新增 V0.7 一节）

## 3. 测试：实际运行过的（本机，真实结果）

| 命令 | 结果 |
|---|---|
| mvn -B -ntp test（server，原地） | BUILD SUCCESS。common-file 1、core 40、search 6、marketing 20，共 67 个，0 失败 0 跳过 |
| 其中 ReservationsRedisTest（8 个） | 在随机端口拉起真实 redis-server 8.x：1000 人 × 4 次并发正好 100 个受理、库存 0、Stream 100 条；并发预热只创建一次；同人换键；拒绝零写入；键缺失/类型损坏；补偿只退一次；重建；键跨活动 |
| 其中 ClaimWorkerTest（6 个） | H2（MySQL 模式，直接加载 infra/marketing.sql）：150 条消息 / 库存 100 → 100 张券、50 条 FAILED+VERIFY；重复投递只发一次；每人一张；时间窗与校区；伪造与格式错误消息 |
| server 复制到临时目录后 mvn -o package -DskipTests | BUILD SUCCESS，营销 JAR 含 4 个 Lua 与 mysql-connector-j、openfeign |
| admin 复制到临时目录后 mvn -o compile | BUILD SUCCESS（若依含 CampaignController） |
| apps/web：vue-tsc --noEmit；vite build 到临时目录 | 通过 |
| apps/admin-web：vite build 到临时目录 | 通过（生成 campaign 页面 chunk） |
| npx playwright test --list tests/coupons.spec.ts | 5 个用例可解析 |
| Windows PowerShell 5.1 Parser：test-v07.ps1、db.ps1、start.ps1、admin-start.ps1 | 0 个语法错误 |
| node --check tests/v07/*.mjs | 通过 |

## 4. 没有运行的（以及原因）

- infra/test-v07.ps1（功能、1000 人 × 4000 请求、三项故障）：需要 root 库密码、建库建账号、启动 Java 进程和 RabbitMQ 虚拟主机，按约定交 Codex。没有任何压测数字，不得视为通过。
- apps/web/tests/coupons.spec.ts：需要演示栈运行在新版本 JAR 上并读取演示账号密码；写入用例还会在演示库留下活动和领取记录（需 STARHUB_WRITE_TEST=1）。
- 演示栈上的数据库迁移（db.ps1 / admin-start.ps1 的新步骤）未执行。
- 本机没有 PowerShell 7，语法检查用的是 5.1 的解析器；test-v07.ps1 按 5.1 兼容写法编写（显式 UTF-8 管道编码）。

## 5. Codex 验收命令（仓库根目录）

~~~powershell
mvn -B -ntp -f server/pom.xml test
# 运行中的服务占用 JAR 时，先复制 server 到其他目录再打包，然后用 -ServerRoot 指向它
mvn -B -ntp -f <副本>/server/pom.xml package -DskipTests
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1 -ServerRoot <副本>/server
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1 -ServerRoot <副本>/server -Nacos
# 更新演示栈后：
./infra/stop.ps1; ./infra/start.ps1 -Build; ./infra/admin-start.ps1
npm --prefix apps/web test -- tests/coupons.spec.ts
$env:STARHUB_WRITE_TEST='1'; npm --prefix apps/web test -- tests/coupons.spec.ts; Remove-Item env:STARHUB_WRITE_TEST
npm --prefix apps/web test        # 全量回归（含 V0.6 search.spec.ts，campaigns 仍返回 viewerId）
~~~

验收通过的标志：test-v07.ps1 打印 “V0.7 isolated acceptance finished.” 且退出码 0；.local/v07-load.json 中 passed=true，ledger 为 vouchers 100、holders 100、remaining 0、redisStock 0、duplicate 0、oversold 0、unresolved 0、streamPending 0、queue 0/0。

## 6. 已知风险与 V0.8 遗留

- 未做网关级按用户/按 IP 限流，热点活动的请求全部打到营销实例（Lua 很轻，但仍需 V0.8 限流与排队）。
- Redis 未开持久化时，XADD 之后、转发前整个 Redis 丢失会丢掉已 202 的请求（README 写明了恢复步骤和生产建议：AOF + 主从）。
- HS256 共享密钥：营销服务理论上可签发令牌，建议 V0.8 迁到 Core 非对称签名 + JWKS（README 有迁移步骤）。
- 重建前的“队列为空”检查只看 RabbitMQ ready 数，不含 unacked；恢复操作要求先暂停并等待 Stream pending 为 0，残余风险由消费端唯一约束兜底。
- 校区按用户缓存 5 分钟，学生换校区后最长 5 分钟内仍按旧校区判断。
- 每个实例一个消费线程、逐条事务，单机吞吐取决于 MySQL；压测数字待 Codex 实测。
- 未做商家核销、支付、IM、完整对账平台（VERIFY/RECONCILING 只提供诊断与人工处理入口）。
