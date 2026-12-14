# 星集 StarHub｜技术实现设计

配套 [开发路线](01-roadmap.md)。示例 SQL、路径和参数供实现时采用，尚未执行。默认开发机资源有限，先控制常驻进程数量。

## 1. 工程与运行边界

~~~text
starhub/
  server/                   Maven 父工程，统一版本、编码、测试插件
    common/                 错误模型、追踪、事件信封，禁止共享实体与 Mapper
    gateway/                Spring Cloud Gateway
    core/                   Spring Boot MVC，按 identity/catalog/trade/media 划包
  admin/                    RuoYi-Vue 独立 Maven 工程，含 ruoyi-starhub 管理模块
    search/ marketing/ im/  第 5、6、9 周分别独立运行
  apps/                     web、admin-web、merchant、mini、desktop/src-tauri
  packages/                 api-types、web-ui、业务校验
  infra/                    compose、nginx、环境变量样例、备份脚本
  tests/                    e2e、load、fixtures
  docs/                     设计、OpenAPI、决策记录、演示说明
~~~

已选定 **若依后台 + 自研业务**。apps/admin-web 使用 RuoYi-Vue3。admin 与 server 独立构建，server 不引入 ruoyi-common、ruoyi-framework 或 ruoyi-system。分别验证若依分支的 JDK 要求和自研工程的 JDK 21、Boot、Cloud BOM 组合，先跑最小启动测试再冻结版本。用 MyBatis XML 明写竞争更新。每个模块内按 controller → application → domain → infrastructure 分层，事务放在应用服务，禁止在数据库事务中等待外部 HTTP。

~~~mermaid
flowchart LR
  Clients[网页 / 管理 / 商家 / 小程序 / 桌面] --> Edge[Nginx + Gateway]
  Edge --> Core[核心业务]
  Edge --> Admin[若依管理]
  Admin -->|审核命令| Core
  Edge --> Search[搜索]
  Edge --> Market[营销]
  Edge --> IM[聊天]
  Core --> DB[(核心库 + outbox)]
  DB --> Relay[事件转发器]
  Relay --> MQ[RabbitMQ]
  MQ --> Search
  Search --> ES[(Elasticsearch)]
  Market --> R[(Redis 资格与 Stream)]
  R --> Bridge[转发消费者]
  Bridge --> MQ
  MQ --> Worker[营销消费者]
  Worker --> MDB[(营销库)]
  IM --> IDB[(消息库)]
~~~

开发用一个 MySQL 实例分逻辑库、独立账号。各服务只写自己的表。跑腿、社区、活动先在 core 内划包。二手商品和预约共享本地事务，后续若独立订单服务，必须先设计带 reservation_id 和有效期的预留、确认、释放接口及对账任务。拆分条件为需要单独扩容、故障隔离或独立发布。

## 2. 身份、管理和数据隔离

| 调用方 | 接口前缀与目标 | 数据归属 |
|---|---|---|
| 用户网页、小程序、桌面、商家端 | /api/v1/** → 自研业务服务 | app_user、校园身份、店铺成员及业务表 |
| 若依管理前端 | /admin-api/** → Gateway 去除该前缀后转发给若依 | starhub_admin 库中的 sys_user、角色、菜单、操作日志 |
| 若依 ruoyi-starhub 模块 | /internal/admin/** → 业务服务，仅允许受认证的内部调用，公网网关不开放 | 若依无业务库写权限，商品审核、订单变更由业务服务执行 |

首个联调场景为商品审核。管理员在若依查看待审列表并提交决定，core 核验权限、校区和版本，在同一事务中更新商品、写审核记录和事件。双方日志通过 requestId 关联。验收时覆盖无权限、跨校、重复审核和业务服务离线，后台只在业务服务确认成功后显示通过。

- 学生账号与若依 sys_user 管理账号分开。学生可同时是卖家、跑腿员和商家员工。用 campus_membership 与 shop_member 记录资格和作用域。校园认证初期用管理员审核的测试记录。
- 密码用框架密码编码器保存。业务端短期 JWT 带 sub、sid、aud、exp，刷新凭据仅存摘要，轮换并检测重放。网页刷新凭据放 HttpOnly、Secure Cookie，启用 CSRF 防护。桌面交给系统凭据存储。退出撤销 Redis 会话，敏感写操作检查会话和当前角色。
- Gateway 清除外部伪造的身份头；下游校验令牌与受众。若依管理员通过受保护的内部调用携带可验证的操作人凭证，core 复核权限与管理校区。管理员接口单独路由，不能仅靠隐藏按钮。
- 若依菜单组件路径按实际 views 目录填写，例如 starhub/listing/index。列表、审核分别用 starhub:listing:list、starhub:listing:review。审核记录含操作者、对象、旧状态、新状态、理由、时间和 requestId。
- 小程序将登录 code 交后端换取身份，按应用标识与 openid 唯一绑定，绑定已有账号须验证原账号。桌面申请随机二维码和独立兑换密钥，二维码只含短期挑战 ID。手机显示设备并确认，桌面凭密钥原子兑换一次，建议 90 秒失效。WebSocket 只推状态，二维码中不放令牌。

## 3. 数据模型草案

每表默认 BIGINT 主键，API 将长整数 ID 序列化为字符串。金额用整数分，时间用毫秒精度，业务表含 created_at、updated_at。U 表示唯一索引，I 表示查询索引。迁移脚本放各服务 resources/db/migration，种子数据单独加载。

| 表 | 关键字段 | 约束与索引 |
|---|---|---|
| campus / app_user | name、timezone / login、password_hash、status | U(login) |
| campus_membership / shop_member | campus_id 或 shop_id、user_id、role、status | U(范围 ID,user_id,role) |
| media_object | owner_id、object_key、size、mime、purpose、state | U(object_key) |
| listing | campus_id、seller_id、category_id、title、description、price_cent、status、active_order_id、version、published_at | I(campus_id,status,published_at,id)，I(seller_id,status,id) |
| listing_image / favorite | listing_id、media_id、position / user_id、listing_id | U(listing_id,position)，U(user_id,listing_id) |
| review_log | target_type、target_id、operator_id、decision、reason | I(target_type,target_id,id) |
| trade_order | listing_id、buyer_id、seller_id、campus_id、snapshot、price_cent、state、expires_at、request_id | U(buyer_id,request_id)，I(state,expires_at,id)，买卖双方分别建 I(user字段,state,id) |
| outbox / processed_event | event_id、aggregate_id、version、payload、next_retry_at、state / consumer、event_id | U(event_id)，I(state,next_retry_at)，U(consumer,event_id) |
| shop / campaign | campus_id、name、state / shop_id、campus_id、start_at、end_at、total、remaining、state | I(campus_id,state,start_at) |
| claim_request / voucher | request_id、campaign_id、user_id、state、reason / campaign_id、user_id、request_id、state、expires_at、redeemed_at | 两表各 U(request_id)，券 U(campaign_id,user_id) |
| conversation / member / message | pair_key、last_seq / conversation_id、user_id、read_seq / conversation_id、seq、sender_id、client_msg_id、type、body | U(pair_key)，U(conversation_id,user_id)，U(conversation_id,seq)，U(sender_id,client_msg_id) |
| delivery_task | campus_id、owner_id、runner_id、state、version、reward_cent、deadline | I(campus_id,state,id)，I(runner_id,state,id) |
| post / comment / report | campus_id、author_id、type、state / post_id、author_id、body / target_id、target_type、reason、state | I(campus_id,state,id)，I(post_id,id) |
| activity / registration | campus_id、capacity、remaining、start_at / activity_id、user_id、state、checked_at | U(activity_id,user_id) |

## 4. 第一批接口

用户接口以 /api/v1 为前缀，表中 /admin-api 和 /internal 开头的路径使用完整路径。列表默认 20 条，上限 50。写操作从登录态取得操作人，客户端不指定卖家、抢单人或成交金额。重复提交使用 Idempotency-Key，按用户、动作、键记录请求摘要及结果，同键不同内容返回 409。401 未登录，403 权限不足，404 对象不可见，409 状态冲突，429 限流，503 依赖不可用。

| 方法与路径 | 主要输入 | 返回与边界 |
|---|---|---|
| POST /auth/login、/auth/refresh、/auth/logout | 账号密码或会话凭据 | 访问令牌、过期时间或注销结果 |
| GET /me、/me/sessions | 当前会话 | 用户、校区、角色、设备摘要 |
| POST /media/uploads、/media/{id}/complete | 用途、大小、类型、上传回执 | 上传授权，校验后返回可绑定的 mediaId |
| POST /listings、PATCH /listings/{id} | 标题、分类、价格、描述、图片 ID、编辑版本 | 草稿与 version，仅本人可改 |
| POST /listings/{id}/submit | version | PENDING |
| POST /admin-api/starhub/listings/{id}/review → POST /internal/admin/listings/{id}/review | decision、reason、version | ON_SALE 或 REJECTED，重复审核冲突 |
| GET /listings、/listings/{id} | categoryId、maxPriceCent、cursor | 同校公开商品；本人草稿走 /me/listings |
| GET /search/listings、/search/suggest | q、筛选、sort、cursor | items、nextCursor、降级标记 |
| POST /orders | listingId、expectedVersion | 201 返回 orderId、state、expiresAt，竞争失败 409 |
| GET /me/orders、/orders/{id} | side=buyer 或 seller | 当事人可见的订单快照与可执行动作 |
| POST /orders/{id}/cancel、/handover、/confirm | 操作原因，后两项沿用订单路径 | 返回最新状态 |
| POST /campaigns/{id}/claims | 幂等键 | 202 返回 requestId，已领返回原结果 |
| GET /claims/{requestId} | 当前用户 | PROCESSING、SUCCEEDED、FAILED 或 RECONCILING |
| POST /merchant/vouchers/redeem | 单次核销码 | 核销流水，校验门店、有效期、员工权限 |
| POST /conversations、/conversations/{id}/messages | listingId 或 clientMsgId、type、body | 会话 ID 或消息 seq |
| GET /conversations/{id}/messages | afterSeq、limit | 按 seq 正序补拉 |
| POST /tasks、/tasks/{id}/accept | 任务信息或 version | 任务 ID 或接单结果 |

示例：买家看到商品版本为 7，点击预约，前端生成一次请求键并在网络重试时复用。

~~~http
POST /api/v1/orders
Content-Type: application/json
Idempotency-Key: b87c6f56-0ba7-4d20-9eea-a7915c3dfe27

{"listingId":"8001","expectedVersion":7}
~~~

~~~json
{"orderId":"9001","state":"RESERVED","expiresAt":"2027-01-01T09:15:00Z"}
~~~

竞争失败返回 409，示例为 {"code":"LISTING_CHANGED","message":"商品状态或价格已变化，请刷新详情","requestId":"req-42"}。前端保留当前页面并刷新商品，禁止静默按新价格下单。

## 5. 二手交易的事务边界

商品 DRAFT → PENDING → ON_SALE → RESERVED → SOLD。驳回进入 REJECTED，可改后重提。在售修改内容需要重新审核。仅在售可主动下架。预约订单 RESERVED → HANDED_OVER → COMPLETED。预约默认保留 15 分钟，卖家确认交接后等待买家确认，超时未确认转人工处理，不自动重新出售。

1. 校验幂等键并预生成订单 ID。根据当前校区、商品、版本和买家执行条件更新。
2. 在同一事务中先通过 trade_request 唯一键串行化相同用户、操作和请求号。相同参数重试返回已保存的结果，参数不同则返回 409。首次预约成功时读取商品快照，写入订单、日志、OrderChanged 和 ListingChanged 事件并保存幂等结果。任一步失败全部回滚。
3. 取消或过期先按统一顺序锁商品再锁订单，检查操作人、状态和数据库时间。只允许释放 active_order_id 等于本订单的商品。交接也要检查尚未到期。确认完成时同事务更新订单和商品，清空占用并发事件。

~~~sql
UPDATE listing
SET status='RESERVED', active_order_id=#{orderId}, version=version+1
WHERE id=#{listingId} AND campus_id=#{campusId}
  AND seller_id <> #{buyerId} AND status='ON_SALE'
  AND active_order_id IS NULL AND version=#{expectedVersion};
~~~

受影响行数必须等于 1。定时任务每 30 秒分页扫描到期预约，逐笔调用同一取消服务。允许重复调度。定时任务晚到只会延迟释放，不能覆盖新订单。测试用可控时钟或构造已过期数据，避免等待 15 分钟。

## 6. 事件、检索与缓存

- 每次商品写入递增 version，同事务写 outbox，事件带 eventId、type、schemaVersion、aggregateId、version、campusId、occurredAt、traceId 和完整公开快照。转发器短事务租约领取，收到 RabbitMQ 发布确认且路由成功后标记发送完成，失败退避重试，超限进异常队列并告警。
- 数据库消费者将去重记录与业务写入放同一事务，提交后 ACK。ES 消费者按商品 ID 写文档，用原子版本比较丢弃旧事件。下架保留带版本的不可见文档，避免迟到消息复活商品。ES 写成功再 ACK。
- 首版选 outbox。练习 Canal 时先让它监听独立测试表或影子索引，对比延迟与缺失，明确切换位点后再换同步源。避免两套逻辑同时维护正式索引。
- title、description 为 text，分类、校区、状态为 keyword，价格为 long，时间为 date。先以校园词样本验证中文分词。强制过滤校区与 ON_SALE。时间排序用 publishedAt、id 倒序，相关度排序加 _score。游标封装 PIT、最后一条 sort 数组和查询摘要，过期提示重新搜索。高亮只允许受控标记，联想输入防抖并丢弃过期响应。
- 重建时先记录事件位置，向新索引全量导入，补增量，按校区比对数量和抽样版本，追平后切换别名，保留旧索引供回滚。ES 故障降级为 MySQL 有界查询，仅支持基本筛选和时间排序，重置游标。
- 详情缓存键含校园和商品 ID，仅存公开字段。先用 Redis，建议 TTL 60～90 秒，空值 5 秒。提交后删缓存并通过事件重试失效，监测并发回填旧值。热点证据充分再加 Caffeine 短 TTL 和多实例广播失效。敏感内容、订单、资格和库存实时校验，OpenResty 只考虑公共静态内容。

## 7. 限量领取与故障恢复

首版每活动每用户最多领一张，过期不返还名额。MySQL 为最终凭证，Redis 预占仅表示受理。示例采用每场独立 Stream，相关键使用相同 {campaignId} 标签。

1. 活动从 DRAFT → READY → LIVE → ENDED。校验门店、校区、时间、库存。首次预热写元数据、余量、用户映射，禁止运行中直接重置库存。缺失键时暂停受理并触发重建。
2. 网关按用户和活动限流。Lua 先检查原请求、活动、时间、资格和库存，再扣余量、记录 userId → requestId、写 PROCESSING、XADD 待发事件。调用前校验键类型和参数，监控脚本错误与内存，异常暂停并核对部分写入。重复请求返回原 ID。前端按 1、2、4 秒退避查询，超时显示处理中。
3. 转发器用消费者组读取 Stream，发布持久消息到持久队列，确认成功且未退回后才 XACK。定期接管超时 pending。确认丢失会重复投递，用 requestId 去重。
4. 消费者先校验活动和请求归属，按受理时间判断是否在窗口内。事务内锁定请求，若已终态则复用结果。执行下方 SQL，成功插券并写成功事件。唯一键冲突回滚后查已有券。数据库提交后 ACK。结果查询优先查持久化记录，再查临时状态，校验本人。
5. 临时失败重试，未知结果先查库。确定失败且未发券时写失败终态和补偿事件，迟到的消费者不得再处理失败请求。补偿 Lua 只有在用户映射仍等于该 requestId 且未补偿时才归还一次。已存在有效券的用户保留领取标识。
6. 定时比对总量、已发、在途、可用和异常记录。Redis 丢失时停止入口，隔离旧批次并处理队列积压，按数据库已发和可恢复在途记录重建。无法恢复的已受理请求提示核验或重试。若业务要求所有 202 均可追溯，改为先持久化受理记录与 outbox 再返回，重新测吞吐。

~~~sql
UPDATE campaign SET remaining=remaining-1
WHERE id=#{campaignId} AND remaining>0;
~~~

核销时在同一事务校验员工门店、券所属活动、未过期、未核销，条件更新并写唯一流水。报表以已提交核销流水为准。付费模拟版可将发券替换为同库活动订单，UNPAID → PAID 或 CLOSED；支付和关单竞争同一状态，关单成功才回补库存。先约定取消是否允许重新参加，再设计唯一约束。

## 8. 多端流程

**消息同步**　单聊以校区、商品、排序后的双方 ID 生成唯一会话键。发送时验证成员，短事务内锁会话递增 last_seq、插消息和待推送事件。提交后推送，发送方以 clientMsgId 合并本地待发记录。断线后比较服务端 last_seq 和本地连续序号，发现缺口立即补拉，按会话与 seq 去重。已读游标只增不减。多实例可用 Redis 路由在线连接，离线以服务端消息表为准。

**桌面与文件**　每账号单独 SQLite，消息写入与连续游标更新同事务。Vue 拖入文件后调用 Rust 的 start_upload，Rust 读取授权文件、计算摘要、申请限定对象路径的临时上传权限，通过 Channel 回报已传字节、总量、状态。保存 uploadId 与分片回执，重启核对文件是否变化再续传。服务端核验对象、大小和实际类型，检查完成才绑定消息。下载前检查会话成员，使用短期私有链接；清理未绑定对象。开发期可用本地存储适配器。

**跑腿**　OPEN → ACCEPTED → PICKED_UP → DELIVERED → COMPLETED。大厅只显示区域，获授权的接单人才能看到详细地址。Redis GEO 只返回候选 ID，数据库检查同校、资格、非本人、状态与版本后条件更新。取件前超时可清空 runner_id 并递增 version，旧请求必须同时匹配 runner_id 和 version。取件后异常转人工。无地图密钥时使用校园区域筛选。

**社区与活动**　帖子复用图片与审核能力，失物认领通过私聊核实。报名用活动余量条件更新和唯一报名记录同事务，取消只释放一次。签到校验短期活动码、时间、报名状态，重复签到返回原时间。商家看板按店铺时区汇总发放量、核销量、核销率，SSE 推更新提示，重连重新拉汇总。

## 9. 测试、观测与交付

| 场景 | 执行方式 | 通过标准 |
|---|---|---|
| 越权 | 两校、两商家、第三方会话、伪造身份头 | 无跨范围数据或写入 |
| 二手竞争 | 同版本 50 并发，重复键重试，取消后重放旧任务 | 有效预约至多一笔，成功结果可重查，新订单不受影响 |
| 搜索 | 连续发送 v3 下架、v2 上架、v3 重复；切换索引 | 最终不可见，稳定快照翻页无重复 |
| 秒杀 | 1000 不同用户竞争 100 张，每人再重试 3 次 | 无故障且充分重试后发出 100 张，100 名持有人，余量 0，未决数 0 |
| 故障 | 分别在预占后、发布后、数据库提交后终止进程，再重启 | 无超发和重复补偿，积压可追踪并最终处理 |
| 聊天 | 断网、乱序、重复发送、切换账号 | 连续序号补齐，无重复展示和串号 |
| 部署 | 空库迁移、备份还原、回退应用镜像 | 核心流程通过，迁移与上一版本兼容 |

后端用 JUnit 与真实 MySQL、Redis 集成测试，有 Docker 时用 Testcontainers。前端用 Vitest、Playwright。压测用 JMeter 或 k6，限定自有测试环境。记录硬件、数据量、实例数、预热时间、并发梯度、限流配置、吞吐、P95/P99、错误率、队列清空时间与数据库锁等待。分别统计 HTTP 受理和业务完成耗时，售罄、重复与系统错误分开统计。每组重复三次，保留原始报告。

Compose 按 base、async、search、observability 分组，应用先从 IDE 启动。Nginx 对外提供 HTTPS 与 WebSocket 转发。日志串联 traceId、requestId、eventId，过滤令牌、聊天内容和精确地址。关注最老未发送事件、死信数、搜索延迟、库存差异与在线连接数。

GitHub Actions 在提交时跑编译、单测、迁移与前端构建，集成测试通过后按标签构建镜像和 Windows 包。发布前备份，数据库先扩展字段再切换应用，删除旧字段延后。交付包含环境模板、启动顺序、演示数据、OpenAPI、架构图、故障演练记录与压测报告。
