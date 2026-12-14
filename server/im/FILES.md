# 星集 IM 会话附件

## 本地开发与升级

在 IM 专属库执行仓库中的 `infra/im.sql`。旧库会把消息类型约束升级为允许 `FILE`，保留已有会话和聊天记录。IM 进程继续使用只含 SELECT、INSERT、UPDATE 的运行账号。滚动部署时先升级数据库，再升级全部 IM 节点，最后开放客户端文件发送。

本地开发将分片以 MEDIUMBLOB 保存在 IM 数据库。两个节点访问同一份数据，客户端不需要固定连接某个实例。单个分片 1 MiB，MySQL 的 `max_allowed_packet` 应留出 SQL 和协议开销。生产部署前需评估存储增长、备份成本和内容扫描需求。当前只校验摘要和格式特征，不做病毒扫描，不解压文件。

## 请求

所有请求经过 Gateway 并附带有效的 Bearer 访问令牌。写请求带 `X-StarHub-Client: web`。下表中路径以 `/api/v1/im/files` 为前缀。

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | 根路径 | 创建上传，JSON 字段为 conversationId、name、size、sha256 |
| GET | /{id} | 仅上传者可查，重启后以服务端已收分片为准 |
| PUT | /{id}/parts/{index} | 从 0 开始，Content-Type 为 application/octet-stream。可乱序上传。相同内容重试成功，内容冲突返回 409 |
| POST | /{id}/complete | 检查分片齐全，再验证 SHA-256 和格式。错误内容会作废，需重新创建上传 |
| GET | /{id}/download | 消息绑定完成后，双方可登录下载。支持单段 Range，例如 `bytes=1048576-`，越界返回 416 |

文件大小为 1 字节至 50 MiB。允许 PDF、UTF-8 TXT、PNG、JPEG、ZIP。sha256 为原始字节的 64 位小写十六进制摘要。前四个接口返回的 `data` 包括 uploadId、partSize、parts（已收分片序号数组）和 state。每用户最多同时保留 8 个未绑定上传。

完成上传进入 READY 后，通过原有 `POST /api/v1/conversations/{id}/messages` 发送以下形式的请求。

```json
{"clientMsgId":"desktop-20261213-01","type":"FILE","body":{"uploadId":"填入服务端返回的编号"}}
```

在同一事务中检查发送人和会话，变更上传状态为 BOUND，并写消息和 Outbox。发送失败回滚时保留 READY。重试必须使用相同的 clientMsgId。消息的 `file` 含 id、name、size、sha256，取自服务端记录。文件名仅用于展示和下载建议，客户端需让用户选择保存位置并校验下载摘要。

每 15 分钟扫描一次，逐批清理超过 24 小时未更新且未绑定的上传。保留作废记录，释放分片内容。所有下载均经 IM 服务实时校验会话成员，不生成公开文件链接。

## 测试

- `mvn -f server/pom.xml -pl im,gateway -am test` 覆盖双 IM 节点续传、绑定回滚、限额、过期清理、网关分片及 Range。
- `infra/test-v09.ps1` 的 `tests/v09/files-check.mjs` 在隔离环境验证真实网关上传、重复分片、下载摘要及权限。加 `-DesktopTest` 可以继续执行桌面测试。
