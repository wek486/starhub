# 微信登录与桌面扫码

在微信小程序点「微信一键登录」。已绑定的用户直接进入原账号。首次使用时可选择校区并确认建号，或点「绑定已有星集账号」验证原账号密码。已经登录的用户也能在「我的 → 微信登录」绑定。已有账号请优先绑定，另建账号不会迁移订单或消息。

桌面端或网页打开扫码登录，在小程序「我的 → 扫码登录电脑」扫描屏幕上的星集二维码。核对账号、校区和设备后再确认。拒绝或超时后需重新扫码。电脑使用独立会话，可在登录设备中移除。

## 部署

1. 已有数据库先备份，在已完成学生账号及通知表迁移的库执行 [infra/v23.sql](../infra/v23.sql)。脚本针对默认库和 MySQL 用户，自定义环境请调整库名、授权对象，确保 Core 可读写新增绑定记录并可新增用户和学生账号。全新安装已包含这一步。
2. 为 Core 进程注入同一小程序的 `STARHUB_WECHAT_APP_ID` 和 `STARHUB_WECHAT_APP_SECRET`，重启 Core 和更新后的网关。AppSecret 只放服务端，勿提交、写入前端环境或记录换码请求 URL。未配置时仍可用原账号密码登录。
3. 在小程序后台将 HTTPS 网关域名加入 request 合法域名。前端构建环境设置公开的 `STARHUB_WECHAT_APP_ID` 和 `VITE_API_BASE`，后者形如 `https://api.example.com`，不带尾斜杠和 `/api/v1`。在项目根目录运行 `npm --prefix apps/mobile run build:mp-weixin`。npm 构建后会将公开 AppID 写入生成的 project.config.json。
4. 用微信开发者工具导入 `apps/mobile/dist/build/mp-weixin`，检查 AppID 和域名校验，真机验证建号、退出重登、绑定另一个测试微信、扫码确认与拒绝。绑定测试请使用专用账号。V0.24 起可在小程序「账号与安全」换绑或解绑微信（解绑前须先设置登录密码），仍不支持合并两个账号，见 [V0.24 报告](24-v24-report.md)。

## 身份与测试边界

小程序每次通过 [uni.login](https://uniapp.dcloud.net.cn/api/plugins/login.html) 取新凭证，Core 调用微信 code2Session。数据库只保存 AppID 与 OpenID 组合的 SHA-256 摘要来定位星集用户。更换 AppID 会改变映射。此摘要无法还原支付所需的 OpenID。校区由用户选择，不代表学籍认证。微信新建账号没有可用的默认密码：电脑端请用小程序扫码，或先在小程序「账号与安全」设置密码（可顺便把自动生成的 wx_ 账号名改一次）。

运行 `mvn -f server/pom.xml package` 后，在具备本地集成测试依赖的 Windows 环境运行 `pwsh -NoProfile -File infra/test-v18.ps1 -Wechat`。临时 MySQL、Redis 与真实 Core 使用测试类路径中的换码替身，验证注册竞争、凭证重放、绑定冲突和扫码一次性兑换。生产包不包含替身。构建小程序后可运行 `node tests/v18/wechat-mobile.mjs` 验证编译产物的登录和会话恢复逻辑。
