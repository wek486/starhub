## 星集 StarHub v1.0.0：16 周路线图完成

一个能讲清楚并发正确性、能从故障里恢复的校园全栈项目：二手交易、限量抢券、即时聊天、跑腿、社区与活动、商家工作台、扫码登录与通知中心，五个端。

**在线体验**：<https://wek486.github.io/starhub/>（浏览器内的模拟后端，账号 `student1` / 密码 `starhub`，数据只存在你的浏览器里）

### 这个版本（V0.15，第 16 周）

- **全链路请求号**：网关统一发放 `X-Request-Id`，经过 Core、IM、营销服务，经 Feign 调用，再经 RabbitMQ（AMQP correlationId）到发券 Worker，日志里都是同一个 ID；`infra/trace.ps1 -Id` 一次查全。
- **备份与还原**：`infra/backup.ps1` / `infra/restore.ps1`，带 SHA-256 校验、逐表行数核对、防误覆盖、还原到新库。
- **部署与回滚**：`infra/deploy.ps1`，健康检查失败自动回滚，`-Rollback` 手动回滚。
- **新环境复现**：`infra/test-v15.ps1` 只用仓库里的 SQL 建出全新环境，跑通登录、预约、聊天、抢券，再做备份 → 还原 → 切换 → 坏版本回滚演练。
- **CI**：新增仓库卫生检查、移动端类型检查、Windows 桌面端构建与 Rust 测试；打标签自动发布本页附件。
- **文档**：[架构说明](https://github.com/wek486/starhub/blob/main/docs/16-architecture.md)、[答辩脚本](https://github.com/wek486/starhub/blob/main/docs/17-defense.md)、[V0.15 报告](https://github.com/wek486/starhub/blob/main/docs/18-v15-report.md)、[压测原始数据](https://github.com/wek486/starhub/tree/main/docs/loadtest)。

### 附件

| 文件 | 内容 |
|---|---|
| `starhub-server-*.zip` | 5 个服务的 JAR + `infra/`（SQL、启动、备份、部署脚本） |
| `starhub-web-*.zip` | 学生网页端静态文件（需要反向代理 `/api` 到网关） |
| `starhub-admin-web-*.zip` | 若依管理后台前端 |
| `starhub-mobile-h5-*.zip` / `starhub-mp-weixin-*.zip` | uni-app H5 与微信小程序（小程序用微信开发者工具导入） |
| `StarHub_*_x64-setup.exe` | Windows 桌面端安装包（未签名，SmartScreen 可能提示“未知发布者”） |

本地完整运行见 [README 的快速开始](https://github.com/wek486/starhub#-快速开始windows)。所有密码在首次初始化时随机生成，仓库与附件里没有任何口令或云凭据。
