# V0.24 统一用户中心

一个人在星集只有一个账号（`app_user.id`）。账号密码、微信、扫码登录都落到同一个账号上，小程序 / H5、网页、桌面端和若依后台看到的是同一份资料、同一张设备表、同一份登录记录。

## 做了什么

| 需求 | 实现 | 入口 |
|---|---|---|
| 资料管理 | 头像（自己上传的图片）、昵称 ≤20 字、简介 ≤120 字、性别（保密/男/女/其他） | 小程序「我的 → 头像」，网页右上角「个人中心」，桌面端「个人中心」 |
| 个人主页 / 唯一账号 | `GET /users/{id}`：昵称、头像、星集号、校区、简介、在售商品；按隐私设置裁剪 | 商品详情「卖家主页」、黑名单、我的主页 |
| 微信绑定 / 解绑 / 换绑 | 换绑把账号改绑到当前微信（旧微信立即不能登录）；解绑必须先有登录密码，并用密码确认 | 小程序「账号与安全」 |
| 微信注册用户设置密码 | 微信建的 `wx_` 账号用微信凭证证明身份后设置密码，账号名可顺便改一次 | 小程序「账号与安全 → 账号与密码」 |
| 改密 / 找回密码 | 改密要旧密码，成功后踢掉其他设备；找回用已验证邮箱的 6 位验证码，成功后踢掉所有设备 | 各端「账号与安全」，网页 / 小程序登录页「忘记密码」 |
| 邮箱绑定 | 验证码 10 分钟有效、60 秒冷却、每天 10 次、错 5 次作废；一个邮箱只能绑一个账号 | 「账号与安全 → 邮箱」 |
| 登录历史与设备 | 每次登录（含失败）记方式、设备、打码后的网络（IPv4 只留前两段）；设备列表显示登录方式与网络；一键退出其他设备 | 「账号与安全」 |
| 异常登录提醒 | 新设备 → 安全通知；新设备且新网络，或 15 分钟内 5 次以上密码错误 → 「异常登录提醒」，绑了邮箱且开着开关再发邮件 | 通知中心、邮件 |
| 隐私设置 | 主页可见范围（所有人 / 同校区 / 仅自己），是否展示在售商品、性别，是否邮件提醒 | 「隐私与黑名单」 |
| 黑名单 | 拉黑后对方看不到你的主页；IM 双向拒绝新建会话和发消息（403 `BLOCKED`） | 个人主页「拉黑」，「隐私与黑名单」 |
| 账号注销 | 输入「注销」并验证身份 → 7 天冷静期（可撤销）；有进行中的订单、在售商品、跑腿单时不能提交；到期后匿名化：账号名改成 `del_xxx`，资料、邮箱、微信绑定、黑名单、登录记录删除，交易记录匿名保留 | 小程序 / 网页「账号与安全」 |
| 若依后台用户管理 | 按账号、昵称搜索，按状态筛选（正常 / 停用 / 注销中 / 已注销）；详情含设备、近 20 次登录、处置记录；停用（附原因，立即下线）、启用、强制下线、重置资料、解绑微信，全部写审计并通知用户 | 若依「星集运营 → 用户管理」 |
| 多端个人中心统一 | 三端共用同一套字段与文案（`account.ts` 同源三份）；网页新增 `#account`、`#account/security`、`#account/privacy`、`#user/<id>`；桌面端新增「个人中心」侧栏 | 见下 |

各端能做的事有意不同：微信凭证只有小程序拿得到，所以「设置密码（微信账号）」「绑定 / 换绑微信」只在小程序里；桌面端不做头像上传、邮箱、微信和注销，面板里会提示去网页或小程序。

## 接口

学生端（需要登录，除注明外）：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/me/account` | 账号总览：资料、是否有密码、微信、邮箱（打码）、隐私、注销状态 |
| PUT | `/api/v1/me/profile` · `/api/v1/me/privacy` | 改资料 / 隐私 |
| POST | `/api/v1/me/password` | 改密或首次设密（旧密码或微信凭证证明身份） |
| POST | `/api/v1/auth/password/forgot` · `/reset` | 找回密码（免登录，对任意账号邮箱组合返回同样结果） |
| POST | `/api/v1/me/email/code` · `/verify` · `/remove` | 邮箱绑定 |
| POST | `/api/v1/me/wechat` （`replace: true` 换绑）· `/api/v1/me/wechat/unbind` | 微信绑定 / 换绑 / 解绑 |
| GET | `/api/v1/me/logins?before=&limit=` | 登录记录（游标翻页） |
| POST | `/api/v1/me/sessions/revoke-others` | 退出其他设备 |
| GET | `/api/v1/users/{id}` | 个人主页 |
| GET / PUT / DELETE | `/api/v1/me/blocks[/{id}]` | 黑名单（上限 500） |
| GET / POST | `/api/v1/me/deletion`，POST `/api/v1/me/deletion/cancel` | 注销检查、申请、撤销 |

内部（若依经 `X-Internal-Key` 调用 Core）：`GET /internal/admin/users`、`GET /internal/admin/users/{id}`、`POST /internal/admin/users/{id}/{disable|enable|sign-out|reset-profile|unbind-wechat}`（原因 2–100 字）。IM 经 `GET /internal/im/blocks?a=&b=` 查黑名单（5 秒缓存，Core 不可用时用 10 分钟内的旧结果，再不行放行）。

网关把按可信代理解析出的客户端地址放进 `X-StarHub-Client-IP` 转给后端（客户端自带的同名头会被替换），Core 的登录记录据此打码显示网络；Spring Cloud Gateway 会丢掉不可信的 X-Forwarded-For，没有这一步线上所有登录都会显示成「本机」。网关新增两条限流：找回密码按 IP（10 个，0.1/s），发邮箱验证码按用户（5 个，0.05/s）。Core 自己还按账号和邮箱限流。

## 数据库

[infra/v24.sql](../infra/v24.sql)（可重复执行，需在 v23.sql 之后）：

- `student_account` 加 `state`（ACTIVE / DISABLED / DELETED）、`password_set`、`password_changed_at`、`disabled_reason`、`delete_after`；V0.24 之前由微信创建且没改过密码的 `wx_` 账号标记为 `password_set=FALSE`。
- 新表 `user_profile`、`user_email`、`login_history`、`user_block`、`account_audit`。
- 给 `'starhub'@'127.0.0.1'` 补最小授权（student_account 的 UPDATE、wechat_identity 的 DELETE 等），不给整库 DELETE。

若依菜单：[infra/admin-v24.sql](../infra/admin-v24.sql)（菜单 9019 用户管理、9020 账号处置按钮，权限 `starhub:user:list` / `starhub:user:manage`），`admin-start.ps1` 已自动执行。

## 部署

1. 先备份。已有库依次执行 `v24.sql`、`admin-v24.sql`；`infra/db.ps1` 和 `infra/linux/install.sh` 的全新安装已包含 v24.sql。
2. 邮件（可选）：给 Core 注入 `STARHUB_MAIL_HOST`、`STARHUB_MAIL_PORT`（默认 465）、`STARHUB_MAIL_USER`、`STARHUB_MAIL_PASSWORD`、`STARHUB_MAIL_FROM`、`STARHUB_MAIL_SSL`（默认 true）。不配置时邮箱绑定、找回密码在界面上显示「邮件服务未开通」，其余功能不受影响。授权码只放服务端环境变量。
3. 注销到期任务默认每 10 分钟跑一次（`starhub.account.deletion-job-ms`），登录记录保留 180 天。
4. 重新打包 Core、IM、网关，重建网页、H5 / 小程序、若依前端和桌面端。

## 测试

全部在隔离环境里跑：临时 mysqld + Redis（随机端口）或独立测试库，没有动演示库，也没用演示端口。

| 项目 | 结果 | 说明 |
|---|---|---|
| Core + IM 单元测试 | PASS | 87 个（Core 62，含新增 AccountsTest 9 个；IM 25），0 失败 |
| 网关单元测试 | PASS | 14 个，含新增两条限流规则的加载；另加 `ClientIpFilterTest`（3 个断言），并用真实网关 jar + 回显后端验证转发头 |
| `infra/test-v24.ps1`（新） | PASS | 真实 Core + IM，12 项：登录记录 / 异常登录 / 退出其他设备、资料隐私主页、邮箱绑定、找回密码、微信设密解绑、换绑、黑名单（含 IM 403）、后台停用启用审计、注销与匿名化；邮件用测试类路径里的文件替身，并检查日志里不出现邮箱明文 |
| `infra/test-v18.ps1 -Wechat` 回归 | PASS | 微信注册、重放、冲突、绑定、扫码兑换 + 外卖链路。注意：该脚本按 PowerShell 7 写的，在本机 5.1 上第 4 行会因原生命令 stderr 直接报错；这次是在副本里把 `$ErrorActionPreference` 改成 Continue 跑的（所有步骤仍按退出码判定），仓库里的脚本没改 |
| `infra/test-v14.ps1` 回归 | PASS | 扫码登录、踢出与补齐、通知中心、网页 + H5 浏览器流程、网关限流、日志扫描全过；Core 只用 SELECT + SQL 文件里的 31 条表授权运行（含 v23/v24 新授权）。网页端设备入口从弹窗改成了「个人中心 → 账号与安全」，测试已同步。为此临时启动了 MySQL 13306，跑完已关闭 |
| 桌面端 Rust 测试 | PASS | 5 个，含新增接口白名单测试 `api_allowlist` |
| 类型检查 / 构建 | PASS | 网页（普通版 + 在线体验版）、H5、微信小程序编译、若依前端、若依后端编译、桌面端前端 |
| 网页在线体验版走查 | PASS | Edge 无头：改资料、账号与安全、卖家主页拉黑、隐私与黑名单，无控制台错误 |
| 微信真机、真实 SMTP 发信 | NOT RUN | 没有小程序 AppID 和邮箱授权码 |
| 桌面端安装包、`-DesktopTest` | NOT RUN | 只做了类型检查和 Rust 单元测试 |

运行方式：

```powershell
# 在打包好的副本里：mvn -o -DskipTests package
powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v24.ps1 -ServerRoot <副本>/server
```

旧版本的 test-v06 ~ v18 脚本都加上了 `v23.sql`、`v24.sql`（新 Core 读取账号状态列，缺表会登录失败）。

## 已知限制

- 不支持合并两个账号；同一个微信只能绑一个星集账号。
- 校区仍由用户自选，不是学籍认证。
- 异常登录判断只看设备名和打码后的网络，不做地理位置。
- 黑名单不影响已经成交的订单和公开的商品列表，只影响主页和聊天。
- 在线体验版（GitHub Pages）里改密、邮箱、注销会提示「在线体验版不支持」。
