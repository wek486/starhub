# V0.12 校园社区、失物招领与活动签到 · 交付报告

> 执行：Claude Code（主代理）。日期：2026-12-14。
> 状态只用 PASS / FAIL / BLOCKED / NOT RUN 四种，没有实际运行的项目一律标 NOT RUN。
> 后端在临时副本 .local/qa11 中打包；验收使用临时库 shv12&lt;hex16&gt;、临时 Redis 16386、端口 8086/8118/5186，结束后由脚本删除。没有动演示库、演示 Redis、ES、RabbitMQ 和 OSS。

**结论**：交付路线图第 14 周（社区帖子、失物招领、活动报名与签到）。第 13 周的商家入驻与核销报表依赖若依商家工作台，放到 V0.13 与第 15、16 周一起做。infra/test-v12.ps1 全量 PASS（接口 5 组 + 浏览器 5 项 + 日志扫描）。

## 1. 业务规则

- 帖子三种：普通帖子 POST、寻物 LOST、招领 FOUND。只在本校区可见，外校一律 404。
- 失物招领：作者可以“标记已解决”（VISIBLE → RESOLVED，重复点击不报错），解决后才能归档；普通帖子可直接归档。归档后只在“我的”里能看到，也不能再评论。
- 举报：每人对同一帖子只算一次（主键 post_id + reporter_id）。累计 3 人（`starhub.community.hide-after-reports`）自动隐藏，作者仍能看到隐藏原因，其他人看不到。
- 后台处置：若依“社区内容审核”页按“已隐藏 / 被举报”两个队列列出；隐藏与恢复都必须写原因并写入 community_moderation 审计表；恢复回到隐藏前的状态（hidden_from），并清零举报计数。
- 活动：同校学生发起，填写时间、地点、人数上限。系统生成 6 位签到码，只有发起人能看到。
- 报名：开始前可以报名或取消；满员返回 409；数据库 CHECK 保证已报名人数不超过上限。
- 签到：开始前 30 分钟到结束之间，报名者输入签到码；重复签到幂等，只记第一次时间；签到后不能取消报名。
- 名单：发起人可以查看报名与签到名单。

## 2. 正确性设计

| 问题 | 做法 |
|---|---|
| 200 人同时抢 50 个名额 | 报名、取消、签到都先 `SELECT … FOR UPDATE` 锁活动行，再改报名行；锁顺序固定为活动行 → 报名行。计数与报名行在同一事务里变化，验收中计数始终等于行数 |
| 取消后空出的名额 | 取消把报名行改为 CANCELLED 并计数 −1；20 人同时抢这 1 个空位，只有 1 人成功 |
| 连点签到 | 条件更新 `checked_in_at IS NULL`，20 次并发只记一次 |
| 猜签到码 | 码空间 10^6；网关按人限流（突发 5 次，之后每 5 秒 1 次），验收中 10 次猜测有 5 次 429 |
| 9 人同时举报 | 自动隐藏是一条带状态条件的更新，只执行一次，审计表只有一条 AUTO_HIDE |
| 评论重试 | 评论要求 Idempotency-Key，唯一键 (author_id, request_id) + INSERT IGNORE，5 次重试只存一条，评论数等于行数 |
| 发帖刷屏 | 网关按人限流：突发 5 帖，之后每 10 秒 1 帖 |
| 翻页重复或漏帖 | 游标是 “毫秒时间戳:id”，按 (created_at, id) 倒序，翻页期间有新帖也不会重复；坏游标 400 |

## 3. 改动清单

| 位置 | 内容 |
|---|---|
| infra/v12.sql | community_post、community_comment、community_report、community_moderation、campus_event、event_enrollment，可重复执行 |
| infra/community-demo.sql | 3 条演示帖子和一场草坪音乐会；db.ps1 初始化时执行 |
| server/core Community.java、CampusEvents.java、CommunityController.java | 帖子、评论、举报、审核队列、活动、报名、签到、名单 |
| server/gateway application.yml | post-create-user、event-checkin-user 两条限流规则 |
| admin PostModerationController + admin-web views/starhub/post + infra/admin-v12.sql | 若依“社区内容审核”菜单（9011 查看、9012 隐藏与恢复），admin-start.ps1 每次启动执行 |
| apps/mobile | 新增“社区”标签页（全部 / 寻物 / 招领 / 活动）、发帖、帖子详情（评论、解决、归档、举报）、活动详情（报名、取消、签到码输入；发起人看签到码）、发起活动 |
| infra/test-v12.ps1、tests/v12/* | 隔离验收脚本、接口检查、Playwright 界面检查 |

### 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | /api/v1/posts | 发帖（需 Idempotency-Key） |
| GET | /api/v1/posts?kind=&cursor= | 本校帖子流，每页 20 条 |
| GET | /api/v1/me/posts | 我的帖子（含归档、隐藏） |
| GET | /api/v1/posts/{id} | 详情与评论 |
| POST | /api/v1/posts/{id}/comments | 评论（需 Idempotency-Key） |
| POST | /api/v1/posts/{id}/{resolve\|archive\|report} | 解决、归档、举报 |
| POST / GET | /api/v1/events | 发起活动 / 本校即将开始的活动 |
| GET | /api/v1/me/events | 我发起和报名的活动 |
| GET | /api/v1/events/{id} | 详情；发起人额外看到签到码 |
| POST / DELETE | /api/v1/events/{id}/enrollment | 报名 / 取消 |
| POST | /api/v1/events/{id}/checkin | `{ "code": "123456" }` |
| GET | /api/v1/events/{id}/roster | 名单（仅发起人） |
| GET | /internal/admin/posts?filter=hidden\|reported | 若依代理调用，需内部密钥 |
| POST | /internal/admin/posts/{id}/moderate | `{ "action": "HIDE\|RESTORE", "reason": "" }` |

## 4. 测试结果

| 项目 | 命令 / 位置 | 结果 |
|---|---|---|
| core、gateway 打包 | `mvn -o -pl core,gateway -am package -DskipTests`（.local/qa11/server） | PASS |
| 若依后端编译（含 PostModerationController） | `mvn -o -pl ruoyi-admin -am compile`（.local/qa11/admin） | PASS |
| 若依前端构建（含社区内容审核页） | `vite build`（输出到 .local/qa11/admin-web-dist） | PASS |
| 小程序类型检查 / H5 构建 / 微信小程序构建 | `vue-tsc --noEmit`、`npm run build:h5`、`npm run build:mp-weixin` | PASS / PASS / PASS |
| V0.12 隔离验收全量 | `infra/test-v12.ps1 -ServerRoot .local/qa11/server`，日志 .local/v12-run.log | PASS |
| ├ 迁移 | v12.sql 连续执行两次 + community-demo.sql | PASS |
| ├ posts | 类型、地点、幂等键校验；同键重放；46 帖分 3 页无重复；类型过滤；坏游标 400；外校 404；5 次并发重试同一评论只存 1 条，计数等于行数；外校不能评论 | PASS |
| ├ reports | 同一人举报 5 次算 1 次；另外 9 人同时举报 → 计数 3、只自动隐藏一次，作者仍看得到原因；审核队列需要内部密钥和原因；恢复清零计数；手动隐藏；审计记录 | PASS |
| ├ lostfound | 归档前必须先解决；只有作者能解决；解决幂等；已解决仍可见；归档后只在“我的”里，不能评论 | PASS |
| ├ checkin | 200 人同时报名 50 个名额 → 50 个 200 + 150 个 409，计数等于行数；重复报名无副作用；3 人取消、20 人抢 1 个空位只 1 人成功；外校、发起人、已开始的规则；坏码和错码 400；20 次连点只记一次；再 30 人签到计数等于 31 行；签到后不能取消；未报名 403；名单；签到窗口两端 | PASS |
| ├ limits | 10 次猜签到码 → 5 个 429；连发 8 帖 → 3 个 429 | PASS |
| ├ 浏览器（Edge，390 px，截图 .local/v12-screens） | 社区帖子流；表单发寻物；同学在“寻物”里找到并评论；作者看到评论、标记已解决、归档（库中 ARCHIVED）；发起人用表单发起活动并看到 6 位签到码；参与者报名、错码被拒、正确签到码签到（库中 1 行） | PASS |
| └ 日志扫描 | core 与网关日志中没有 Bearer 令牌 | PASS |
| 若依“社区内容审核”页面联调 | 需要启动若依与演示库 | NOT RUN（内部接口已在 reports 中验证，页面已编译构建） |
| db.ps1 执行 v12.sql + community-demo.sql | 会重建演示库 | NOT RUN（两个文件都已在临时库执行） |
| 微信开发者工具、真机 | 需要小程序 AppID | BLOCKED |
| V0.6～V0.11 回归 | 本版 core 只新增类，网关只追加两条限流规则 | NOT RUN（V0.11 验收在本版改动前已 PASS） |

## 5. 遗留

- 帖子暂不支持图片；上传要接 OSS，等第 16 周统一处理文件存储与备份时再加。
- 评论没有楼中楼和删除，举报只针对帖子。
- 活动签到码是静态 6 位数字，配合限流防猜；若要防止截图转发，可以在 V0.13 的扫码能力上改为动态二维码。
