# V0.10 Windows 桌面聊天端 · 交付报告

> 执行：Claude Code。Codex 主代理在中途因额度用尽停止，本报告由 Claude 接替它的接口衔接、构建和验收职责后完成。日期：2026-12-13。
> 状态只用 PASS / FAIL / BLOCKED / NOT RUN 四种，没有实际运行的项目一律标 NOT RUN。
> 未提交 Git，未推送，未打标签。后端在临时副本 .local/qa10desk 中打包和测试；验收用临时库、临时 Redis 和临时端口，结束后由脚本清理。没有动演示库、Redis 16379、ES、RabbitMQ 和 OSS。其他代理留下的半成品和临时目录（.local/qa10-im、.local/qa10files、.local/qa-im-fix）原样保留。

**结论**：桌面端（Tauri 2 + Rust + Vue）可以编译、打包并通过隔离环境端到端验收。Rust 单测 4/4，IM 25 和网关 14 个单测通过，test-v09 全量加 `-DesktopTest` 全部 PASS（桌面 10 项）。NSIS 安装包已生成。在另一个 Windows 用户下安装运行、托盘和系统通知的人工检查都是 NOT RUN。

## 1. 接手时的状态

| 部分 | 接手时 | 处理 |
|---|---|---|
| 桌面前端 apps/desktop/src | 已写完（Claude Code 子任务），未接 Rust 推送 | 补上推送、离线打开、登录过期，见第 2 节 |
| Rust 层 src-tauri | Codex 已写网络层、DPAPI、SQLite、文件命令，但 release 构建编译失败 | 依赖补齐后可编译；修了两处缺陷，见第 2 节 |
| 文件服务 server/im（ChatFiles、FileController、FILES.md） | Explore 已完成，单测通过 | 在副本中复跑通过，未改代码 |
| 已读状态 | V0.9 已有接口，桌面端调用 | 加了端到端验证 |
| V0.9 两处修复与回归 | Codex 称已过 IM 单测、订单回归、V0.7 千人抢券 | 未逐项复跑；IM 单测和 test-v09 全量在本次重跑中通过 |
| V0.8 回归 | Codex 停下时正在运行 test-v08（副本 .local/qa09） | 进程自行跑完，日志 .local/qa10-v08.log 结尾为 `exit 0`；本人没有启动或干预 |

## 2. 本次修改

| 文件 | 修改 | 原因 |
|---|---|---|
| src-tauri/src/cache.rs | 缓存从“由 seq 1 起连续”改为每个会话一个连续窗口 [floor, cursor]；首次保存（通常是最新一页）开窗，旧页向下扩，新页向上扩，空洞之后的行先存但不展示 | 原逻辑要求先有 seq 1，超过 30 条消息的会话只缓存了最新一页，cursor 一直为 0，断网时什么都看不到 |
| src-tauri/src/main.rs | 会话文件写入改用 MoveFileExW（允许复制、覆盖、写穿）替代 fs::rename；新增单测 | 端到端测试中真实触发 `os error 17`：父进程是打包应用时 AppData 被虚拟化，rename 失败，登录直接报错 |
| src-tauri/src/files.rs | 下载落盘同样用上面的替换函数；新增仅 debug 构建生效的 `STARHUB_DESKTOP_TEST_DIR`，测试时代替原生选择/保存对话框 | 自动化测试无法操作原生对话框；release 构建不读取这个变量 |
| src-tauri/Cargo.toml | windows-sys 增加 Win32_Storage_FileSystem 特性 | MoveFileExW |
| src/im/client.ts | 监听 Rust 发出的 `im-changed`（WebSocket 推送）立即刷新，轮询从 3 秒降到 15 秒兜底；打开会话先读 SQLite 再联网，断网时保留缓存窗口并显示离线；有缓存的会话列表在断网时直接显示，不再报“加载失败”；Rust 清掉会话后回到登录页；启动时显示“连接中” | 原实现忽略 Rust 推送，打开会话第一步就联网，断网时缓存用不上 |
| tests/live.mjs | 重写为 10 项桌面端到端检查（第 3 节）。应用经本地 TCP 中继 18084 连测试网关，中继关闭即断网 | 原测试没有覆盖推送、已读、文件、断网和补齐 |

没有改动后端代码和数据库脚本。

## 3. 测试结果

| 项目 | 命令 / 位置 | 结果 |
|---|---|---|
| Rust 单测（DPAPI 往返、缓存窗口与回滚和账号隔离、文件授权按账号隔离、原子替换） | `cargo test --offline`（apps/desktop/src-tauri） | PASS 4/4 |
| 前端类型检查与构建 | `npm run build`（apps/desktop） | PASS |
| IM + 网关单测 | `mvn -o -pl im,gateway -am test`（.local/qa10desk/server） | PASS（IM 25，网关 14） |
| V0.9 隔离验收全量 + 桌面 | `infra/test-v09.ps1 -ServerRoot .local/qa10desk/server -DesktopTest` | PASS（第一次运行桌面部分 FAIL，暴露了 os error 17，修复后重跑全部 PASS；日志 .local/qa10desk/test-v09-desktop.log） |
| 桌面 1 | 经 Rust 登录，session.bin 中不含明文令牌与刷新凭据（DPAPI） | PASS |
| 桌面 2 | 经 Rust 发消息，同 clientMsgId 重放只存一条 | PASS |
| 桌面 3 | 对方回复，Rust WebSocket 推送触发 im-changed | PASS |
| 桌面 4 | 桌面端标记已读，对方看到 peerReadSeq 前进 | PASS |
| 桌面 5 | 1.5 MiB 文件经 Rust 分 2 片上传，发 FILE 消息，对方与桌面端分别下载，SHA-256 一致 | PASS |
| 桌面 6 | 重新加载页面后从 DPAPI 会话恢复并显示会话 | PASS |
| 桌面 7 | 断网重启：只靠 DPAPI 会话和 SQLite 显示会话列表与消息，显示离线提示 | PASS |
| 桌面 8 | 断网期间对方发的消息，恢复网络后无需操作自动补齐 | PASS |
| 桌面 9 | 对方已读我的消息，界面回执变为“已读” | PASS |
| 桌面 10 | 切换账号：旧账号缓存被拒绝，新账号使用自己的空 SQLite；退出后删除 session.bin | PASS |
| NSIS 安装包 | `npx tauri build` → src-tauri/target/release/bundle/nsis/StarHub_0.10.0_x64-setup.exe，3,439,161 字节，SHA-256 D5BCD6CC5360C045C0F3504C6BA3D2013F9EFF510EAD694316A18266E25E78A0 | PASS（构建） |
| release 程序启动冒烟 | 直接运行 release exe，WebView 加载 `http://tauri.localhost/`，标题“星集 · 消息”，随后关闭并删除其数据目录 | PASS |
| 在另一 Windows 用户环境安装并启动 | 需要另建系统账号并安装 | NOT RUN |
| 托盘菜单、关闭到托盘、系统通知、原生拖拽与对话框 | 需要人工操作桌面 | NOT RUN |
| V0.8 回归 | Codex 启动，.local/qa10-v08.log | 日志显示 PASS（exit 0），非本人运行 |
| 订单浏览器回归、订单同步/异步、V0.7 千人抢券 | Codex 报告通过 | 本次 NOT RUN（未复跑，结果以 Codex 记录为准） |

说明：Tauri 打包时从 GitHub 官方发布页下载了 nsis_tauri_utils（CLI 自带哈希校验）。

## 4. 设计要点

- **网络**：所有 HTTP 和 WebSocket 都在 Rust 层。WebView 只能通过 `api` 命令访问 `/conversations*` 和 `/im/unread` 的 GET/POST，文件走专用命令。401 时在锁内刷新一次，刷新被拒则删除本地会话。WebSocket 首帧带一次性票据，推送只当作“有变化”的信号，数据仍通过 HTTP 重新读取；断线指数退避，最长 30 秒，并且在退避期间也检查账号是否切换。
- **登录状态**：访问令牌和刷新凭据用 Windows DPAPI（当前用户范围，禁止弹 UI）加密后存为 session.bin，换一个 Windows 用户无法解密。
- **账号隔离**：每个账号一个 `user-<id>.sqlite3`，每条命令都带 account 参数，Rust 先核对当前登录账号再开库；文件授权同样按账号绑定。前端用 epoch 丢弃切号后才返回的结果。
- **文件**：只接受原生对话框或拖拽得到的文件句柄，不会重新打开 WebView 传来的路径。服务端分片存 MySQL（本地存储，不写 OSS）。同一文件重新选择后可以按服务端已收分片续传。下载先写同目录临时文件，校验长度和 SHA-256 后再替换为目标文件。

## 5. 已知限制

1. 桌面端固定连接 `http://127.0.0.1:<STARHUB_DESKTOP_PORT|8080>/api/v1`，正式发布前需要改为可配置的 HTTPS 地址。
2. 凭据用 DPAPI 加密文件保存，而不是 Windows 凭据管理器；安全性同样绑定到当前 Windows 用户。
3. 上传时整个文件读入内存（上限 50 MiB）；续传依赖重新选择同一文件，应用重启后不会自动继续。下载不支持断点续传。
4. 系统通知只在窗口未聚焦时发出，内容是固定文案，不含消息正文。
5. 扫码登录、设备管理属于 V0.15，本版本没有实现。

## 6. 运行状态与复核建议

- 当前 MySQL 13306 和 Nacos 8848 仍在运行，是 Codex 为回归测试启动的，我没有停止它们。RabbitMQ 和 ES 已经不在监听。
- 复核时可以运行：`cd apps/desktop/src-tauri; cargo test --offline`，然后 `powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v09.ps1 -ServerRoot .local/qa10desk/server -DesktopTest`（需要 MySQL 13306 和 apps/desktop/src-tauri/target/debug 下的程序）。
- 第 3 节中 NOT RUN 的两项需要人工完成：在另一 Windows 用户下安装 setup.exe 并登录；检查托盘、通知、拖拽发送和另存为对话框。
