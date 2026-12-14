# V0.13 商家工作台 · 交付报告

> 执行：Claude Code（主代理）。日期：2026-12-14。
> 状态只用 PASS / FAIL / BLOCKED / NOT RUN 四种，没有实际运行的项目一律标 NOT RUN。
> 后端在临时副本 .local/qa11 中打包；验收使用临时库 shv13&lt;hex16&gt;（Core）和 shv13&lt;hex16&gt;m（营销，只有 SELECT/INSERT/UPDATE 权限），临时 Redis 16387，端口 8087/8119/8136/5187，结束后由脚本删除。没有动演示库、starhub_marketing、演示 Redis、RabbitMQ、ES 和 OSS。

**结论**：交付路线图第 13 周（商家申请、后台审核、员工权限、活动配置、核销流水、ECharts 报表）。验收标准“两家店互不可查，日报与核销明细一致”已用真实数据跑通。infra/test-v13.ps1 全量 PASS（接口 12 项 + 浏览器 5 项 + 日志扫描）。

## 1. 业务规则

- **开店申请**：学生填写店名、类别、地址、介绍提交申请，校区取自 Core，不信任请求。每个账号同时只能有一份待审核申请或一家已开通的店。待审核时可以撤回，被驳回后可以修改重新申请。
- **平台审核**：若依“商家入驻审核”页面。通过时在同一个事务里创建门店，并把申请人设为店长（MANAGER）；驳回必须写原因，申请人能看到。
- **店员**：
  - 店长生成 10 位邀请码，24 小时有效，只能用一次，同一家店最多 5 个未使用的码。码只显示一次，库里只存 SHA-256。
  - 同校区学生输入邀请码成为店员（STAFF）。
  - 店长可以停用或恢复店员，但不能停用自己或其他店长。停用后，该店员的下一次核销、查询和工作台访问都会被拒绝（403）。
- **权限**：

| 功能 | 店员 | 店长 |
|---|---|---|
| 核销 | ✓ | ✓ |
| 核销流水 | 只看自己核销的 | 全店 |
| 经营报表、店员管理、活动草稿 | ✗ | ✓ |

  服务端逐个接口检查权限，网页只是按同样的规则显示标签页。
- **核销流水**：按门店时区的日历日筛选，最多 92 天，游标翻页，券码打码显示。
- **经营报表**：
  - 每日核销柱状图（ECharts，按门店时区分日），有日均参考线和表格视图。
  - 合计、日均、最多的一天。
  - 店员核销排行。
  - 各活动的领取、核销和核销率。
- **活动草稿**：店长为自己的门店起草限量活动。门店编号由服务端强制为店长所在的店，请求里写别的店也没用。草稿写入审计事件 MERCHANT_DRAFT。平台在若依“限量活动”里预热后才上线；学生看不到草稿。

## 2. 正确性设计

| 问题 | 做法 |
|---|---|
| 同一账号并发提交多份申请 | 生成列 `open_user = IF(state IN ('PENDING','APPROVED'), user_id, NULL)` 上建唯一键，10 个不同请求同时提交只进 1 份；(user_id, request_id) 唯一键实现幂等重放 |
| 平台重复点“通过” | 审核时 `SELECT … FOR UPDATE` 锁住申请行，只处理 PENDING；8 个并发审批只建出 1 家店 |
| 一个邀请码被多人同时使用 | 加入时 `FOR UPDATE OF i` 只锁邀请行，再按 `used_by IS NULL AND expires_at > now` 条件更新；10 人抢同一个码只有 1 人加入 |
| 邀请码数量上限被并发突破 | 生成邀请码时先锁门店行再计数 |
| 停用后还在用旧页面核销 | 核销事务内会再查一次成员状态（V0.8 已有），停用立即生效 |
| 日报与明细不一致 | 报表和流水用同一个时间范围（门店时区日历日转成 UTC 半开区间）查询同一张 voucher_redemption 表；验收逐日比对两者，并覆盖本地 00:00:00.000 和 23:59:59.999 两个边界 |
| 跨店查看 | 所有门店接口先过 `Merchants.member`，非本店成员 403；A 店的流水里不会出现 B 店的行 |
| 猜邀请码、刷申请 | 码空间 32^10；网关按人限流：加入突发 5 次，之后每 5 秒 1 次；申请突发 3 次，之后每 20 秒 1 次 |

## 3. 改动清单

| 位置 | 内容 |
|---|---|
| infra/marketing-v13.sql | merchant_application、shop_invite，shop_member.display_name，流水索引；演示数据：student3 是湖畔咖啡店长，student1 有一份待审核的“南门快印”申请。可重复执行，db.ps1 自动执行 |
| server/marketing MerchantDesk.java、MerchantDeskController.java | 申请、审核、邀请、加入、停用、流水、报表、活动草稿 |
| server/marketing CampusLookup.java | 新增 profile()，取账号名与校区 |
| server/marketing MerchantDeskTest.java | 时间范围（门店时区、非法时区回退 UTC、上限）和邀请码格式单测 |
| server/gateway application.yml | invite-join-user、merchant-apply-user 两条限流规则 |
| admin MerchantApplicationController + admin-web views/starhub/merchant + infra/admin-v13.sql | 若依“商家入驻审核”（菜单 9013 查看、9014 决定），admin-start.ps1 每次启动执行 |
| apps/web Merchant.vue + src/merchant/* | 商家工作台：门店核销、核销流水、经营报表（ECharts，按需加载）、店员、活动；非成员看到“加入门店”和“申请开店”；市集页对非店员显示“商家入驻”入口 |
| apps/web package.json | 新增 echarts 5.6.0（与若依前端同版本） |
| infra/test-v13.ps1、tests/v13/* | 隔离验收脚本、接口检查、Playwright 界面检查 |

### 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET / POST | /api/v1/merchant/applications | 我的申请 / 提交（需 Idempotency-Key） |
| POST | /api/v1/merchant/applications/{id}/withdraw | 撤回 |
| POST | /api/v1/merchant/invites/join | `{ "code": "…" }` 加入门店 |
| GET | /api/v1/merchant/shops/{shopId}/staff | 店员列表（店长） |
| POST | /api/v1/merchant/shops/{shopId}/invites | 生成邀请码（店长） |
| POST | /api/v1/merchant/shops/{shopId}/staff/{userId}/{disable\|enable} | 停用 / 恢复店员（店长） |
| GET | /api/v1/merchant/shops/{shopId}/ledger?from&to&cursor&limit | 核销流水 |
| GET | /api/v1/merchant/shops/{shopId}/report?from&to | 经营报表（店长） |
| GET / POST | /api/v1/merchant/shops/{shopId}/campaigns | 本店活动 / 起草（店长） |
| GET | /internal/marketing/merchant-applications?state= | 若依代理，需内部密钥 |
| POST | /internal/marketing/merchant-applications/{id}/review | `{ "approve": true/false, "reason": "" }` |

## 4. 测试结果

| 项目 | 命令 / 位置 | 结果 |
|---|---|---|
| 营销单测（MerchantDeskTest、CampaignRulesTest、MerchantsTest、MarketingGuardTest） | `mvn -o -pl marketing -am test -Dtest=…`（.local/qa11/server） | PASS |
| core、gateway、marketing 打包 | `.local/qa11/sync.sh` | PASS |
| 若依后端编译（含 MerchantApplicationController） | `mvn -o -pl ruoyi-admin -am compile` | PASS |
| 若依前端构建（含商家入驻审核页） | `vite build` | PASS |
| 网页端类型检查与构建 | `vue-tsc --noEmit`、`vite build`（报表 ECharts 拆成独立按需加载的包） | PASS |
| V0.13 隔离验收全量 | `infra/test-v13.ps1 -ServerRoot .local/qa11/server`，日志 .local/v13-run.log | PASS |
| ├ 迁移 | marketing-v13.sql 连续执行两次；演示店长和待审申请存在 | PASS |
| ├ apply | 店名、类别、介绍、地址、幂等键校验；同键重放、同键不同内容 409、第二份申请 409；同一账号 10 个并发申请 → 1 份 PENDING + 9 个 409；撤回后可再申请；内部接口需要密钥、网关不路由 /internal；驳回必须写原因且申请人可见；8 个并发审批 → 1 个 200 + 7 个 409、只建 1 家店、申请人成为店长；开店后不能再申请 | PASS |
| ├ staff | 邀请码 10 位、库中只有哈希；10 人同时用一个码 → 1 人加入、9 个 404；店员不能生成邀请码、看店员列表或报表；已是成员 409、外校 404、格式错 400；未使用邀请码上限 5；店长不能停用自己；停用后查询、核销、/me 都 403，恢复后正常 | PASS |
| ├ ledger | 两家店各自造 9 天数据（含本地零点与 23:59:59.999）：报表每日数 = 按上海日历日统计的插入行数 = 当天流水总数；每页 7 条分 5 页取完、无重复、倒序；B 店独立；两店店长和店员互查 403；店员只看到自己的行，报表里的店员统计与之相等；同一幂等键并发 3 次真实核销 → 今天流水和报表各 +1、券码打码；坏日期、反向范围、超过 92 天、坏游标 400 | PASS |
| ├ drafts | 店员 403；时间窗口非法 400；草稿强制落到店长自己的门店、写审计事件、平台活动列表可见、学生看不到 | PASS |
| ├ limits | 10 次猜邀请码 → 5 个 429；连续 6 次申请 → 3 个 429 | PASS |
| ├ 浏览器（Edge，1280 / 390 px，截图 .local/v13-screens） | 市集“商家入驻”入口 → 填表提交 → 审核中；平台通过后变为店长、5 个标签页；生成邀请码，同学在 390 px 加入、只有 2 个标签页；流水合计与同范围报表合计相等，柱状图在 1280 和 390 px 都画出来；店员流水只显示本人记录；起草活动显示“草稿·待平台预热” | PASS |
| └ 日志扫描 | 服务日志中没有 Bearer 令牌，也没有任何一次生成的邀请码 | PASS |
| 若依“商家入驻审核”页面联调 | 需要启动若依与演示库 | NOT RUN（审核接口已在 apply 中验证，页面已编译构建） |
| db.ps1 执行 marketing-v13.sql | 会重建演示库 | NOT RUN（已在临时库执行两次） |
| V0.8 商家页面接口桩测试（merchant.spec.ts，桌面与 390 px） | `npx playwright test tests/merchant.spec.ts`（STARHUB_UI_STUB=1，独立 Vite 5188） | PASS（5 个通过，2 个实链路用例按设计跳过） |
| V0.7、V0.8 营销回归（test-v07 / test-v08） | 需要 RabbitMQ 独立 vhost 与较长压测 | NOT RUN（本版没有改领券和核销代码，营销相关单测通过） |

## 5. 遗留

- 报表只统计核销，没有金额：项目里的券是免费领取的，不把领取量当成交额（见路线图“范围扩展与取舍”）。
- 店员停用后不会收到通知，通知中心在 V0.14 统一做。
- 商家只能起草新活动，草稿的修改和撤回仍由平台在若依里处理。
