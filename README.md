# 心语 · 心理支持助手

使用本地 Ollama 提供普通问答和心理支持对话。训练前的 Qwen2.5-7B-Instruct 负责意图判断和生成，训练后的 Psy 负责风险评级。网页支持流式回复、停止回答、账号登录和长期记忆。

## 快速开始：本地试用

安装 JDK 21 和 Maven 3.9+ 后，在克隆下来的项目根目录（包含 `pom.xml` 的文件夹）打开终端，运行：

```sh
mvn spring-boot:test-run "-Dspring-boot.run.profiles=full-mock" "-Dspring-boot.run.arguments=--server.port=18082"
```

打开 [本地试用页面](http://127.0.0.1:18082/)，发送 `[CHAT] 你好`。发送 `[CHAT] [SLOW] 你好` 可以试用「停止」，也可以点击「结束并清除会话」。试用版使用预设回复，无需登录、安装 Ollama 或配置数据库。按 `Ctrl+C` 停止服务。

## 使用真实模型

从 [Ollama 官网](https://ollama.com/download) 安装并启动 Ollama。以下 PowerShell 命令在项目根目录运行：

```powershell
ollama pull qwen2.5:7b-instruct-q4_K_M
mvn spring-boot:run
```

打开 [本地网页](http://127.0.0.1:8080/)。默认模式使用手机号登录，四位验证码显示在 Java 启动终端，有效期为 5 分钟。这套登录方式仅用于本机，验证码通过终端获取。

真实风险分类需要另行取得 Psy 权重，按 [Psy 模型说明](psy_release/psy_release/README.md) 导入为 `psy-qwen`，并在启动应用前设置 `$env:OLLAMA_CLASSIFIER_MODEL = 'psy-qwen'`。未配置分类器时，需要评级的消息会得到 `UNKNOWN`。源码仓库提供导入配置和复现说明，模型权重需单独准备。

## 架构与请求流程

```mermaid
flowchart TD
    UI[网页或设备终端] --> API[请求 ID → 登录校验 → ChatController]
    UI --> Auth[注册、登录、长期记忆]
    Auth --> Accounts[(MySQL 账号与偏好)]
    API --> S[ConversationService]
    S --> Signal{明确风险信号？}
    Signal -->|是| Risk[本地 Psy 风险评级]
    Signal -->|否| Intent{本地意图路由}
    Intent -->|普通问答| General[通用问答提示]
    Intent -->|心理咨询、意图不明或调用失败| Risk
    Risk --> KB[Qwen3 Embedding 向量与 BM25]
    Risk -->|仅 HIGH| Alert[MySQL 预警队列 → MCP 邮件工具]
    KB --> Rank[RRF 融合与 Qwen3 Reranker 重排]
    Rank --> Support[心理支持提示]
    Accounts -->|已保存偏好| Support
    General --> Chat[本地 Qwen2.5-7B-Instruct 回答]
    Support --> Chat
    S --> Memory[最近八轮与摘要]
    Memory --> Snapshots[(MySQL 快照)]
    Snapshots --> Redis[可选 Redis 缓存]
    Chat --> SSE[SSE 流式回复]
```

1. 服务生成请求 ID、校验登录和输入，并为当前会话取得流式回复占用。
2. 明确风险信号直接进入 Psy。其余消息由意图路由区分普通问答与心理咨询。普通问答跳过风险评级和心理知识检索，直接生成。
3. 咨询评级后尝试知识检索。空结果最多重试一次，检索失败时仍可生成。`UNKNOWN` 会保留风险未知状态，并生成支持性回应。
4. `HIGH` 先记录预警任务并输出固定安全提示，再走咨询检索与本地生成。后台邮件投递独立于回复流。
5. 正常结束后保存本轮并发送 `done`。点击「停止」会取消模型流，未完成的回复通常不会保存，已入队的预警继续处理。

## 配置与部署

| 配置 | 用途 |
|---|---|
| `OLLAMA_URL` | 默认 `http://localhost:11434` |
| `CHAT_MODEL`、`INTENT_MODEL` | 默认 `qwen2.5:7b-instruct-q4_K_M` |
| `OLLAMA_CLASSIFIER_MODEL` | 本地 Psy 模型名，生产模式默认 `psy-qwen` |
| `KNOWLEDGE_URL` | 本地知识服务地址，例如 `http://127.0.0.1:9002` |
| `MEMORY_MYSQL_URL`、`MEMORY_MYSQL_USER`、`MEMORY_MYSQL_PASSWORD` | 启用 MySQL 时设置 |
| `SPRING_DATA_REDIS_URL` | 启用 Redis 缓存时设置 |
| `MCP_URL`、`MCP_BEARER_TOKEN` | MCP 服务地址和凭据 |

安装依赖、入库及启动步骤见 [知识服务说明](knowledge-service/README.md)。Java 通过 `POST /search` 获取资料片段。向量与关键词各召回 12 条，RRF 融合后重排前 12 条，默认返回 Top 4。切换模型后需用新索引重新入库。

### 账号与会话存储

本地数据库可使用 [Docker Compose](compose.yaml)。设置 `MEMORY_MYSQL_PASSWORD` 后运行 `docker compose up -d --wait`。示例 JDBC 地址为 `jdbc:mysql://127.0.0.1:3306/mental_assistant`，Compose 账号为 `mental_app`。

使用 `production,mysql-memory` 启动时，Flyway 创建账号、会话、长期记忆和预警表。注册密码以 BCrypt 哈希保存。注册用户可主动保存最多 1000 字的偏好，供同一账号后续的常规咨询使用。清空备注后保存即可删除长期记忆。「结束并清除会话」只删除当前会话快照。

MySQL 快照默认保留 30 天，使用 `MEMORY_RETENTION` 调整。启用 `mysql-memory,redis-memory` 可增加 Redis 缓存，缓存过期时回读 MySQL。

### 生产启动

参考 [环境变量样例](.env.example) 和 [HTTPS 代理样例](deploy/Caddyfile.example)。设置数据库凭据和 `APP_PUBLIC_ORIGIN`，然后运行：

```powershell
mvn verify
java -jar target/mental-assistant-0.1.0.jar --spring.profiles.active=production,mysql-memory
```

生产模式使用 HTTPS 安全 Cookie、账号会话隔离、同源校验和限流。应用和管理端口均绑定回环地址，只把应用端口接入 HTTPS 代理。健康检查和 Prometheus 指标默认通过 `127.0.0.1:9091` 的 `/actuator/health` 与 `/actuator/prometheus` 查看。

## MCP 邮件预警

MySQL 队列先保存风险事件，后台再调用 `record_and_notify_risk`。任务可在重启后恢复，并使用同一事件 ID 退避重试。工具受理状态为 `TOOL_ACCEPTED`，邮箱送达需由可信回执确认。

运行 [本地 MCP 邮件服务](scripts/mcp-alert-mail.py) 需要 Python 3 和 SMTP 配置。在 PowerShell 设置：

```powershell
$env:SMTP_HOST = 'SMTP 主机'
$env:SMTP_TLS = 'ssl'
$env:SMTP_PORT = '465'
$env:SMTP_USER = 'SMTP 账号'
$env:SMTP_PASSWORD = Read-Host 'SMTP 密码或应用专用密码' -MaskInput
$env:SMTP_FROM = '发件邮箱'
$env:SMTP_TEST_TO = '固定测试收件邮箱'
$env:MCP_BEARER_TOKEN = [guid]::NewGuid().ToString('N')
$env:MCP_URL = 'http://127.0.0.1:9003/mcp'
python scripts/mcp-alert-mail.py
```

Java 进程需使用相同的 `MCP_URL` 和 `MCP_BEARER_TOKEN`。如提供商要求 STARTTLS，将 `SMTP_TLS` 改为 `starttls` 并设置对应端口。工具使用 SQLite 去重，SMTP 受理结果不明时保留记录供人工核对。

预警管理接口位于 `/api/risk-alerts`，使用 `ALERT_ADMIN_TOKEN` 查询状态、审计及处理失败任务。回执接口为 `POST /api/risk-alerts/{id}/receipt`，使用独立的 `ALERT_RECEIPT_TOKEN`。

## API 与验证

| 接口 | 用途 |
|---|---|
| `GET /api/auth/status`、`POST /api/auth/login`、`POST /api/auth/logout` | 登录状态、登录、退出 |
| `POST /api/auth/register` | MySQL 账号注册 |
| `GET /api/auth/memory`、`POST /api/auth/memory` | 读取或保存当前账号的备注 |
| `POST /api/chat/stream` | 提交 `sessionId` 和 `message`，接收 SSE |
| `DELETE /api/sessions/{id}` | 清除当前账号范围下的会话 |

生产的浏览器写入接口需携带登录 Cookie 和 `X-App-Request: 1`，登录和注册请求也需要该请求头。SSE 的 `data` 使用 `{requestId,type,code,payload}`，客户端根据 `done` 或 `error` 判断结束状态。

```powershell
mvn test
node --test tests/sse.test.mjs tests/ui.test.mjs
python -m unittest discover -s tests -p test_mcp_alert_mail.py
```

默认 Maven 测试无需数据库。连接专用测试数据库后，设置 `RUN_STORAGE_INTEGRATION=true` 或 `RUN_ALERT_INTEGRATION=true` 单独启用对应集成测试。真实邮箱送达需单独验收。浏览器覆盖范围见 [验收记录](docs/P0-ACCEPTANCE.md)，后续任务见 [TODO](TODO.md)。

本项目用于心理支持工程演示。代码采用 [MIT 许可证](LICENSE)。
