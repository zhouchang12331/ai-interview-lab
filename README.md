# 面试实验室

面向求职练习的全栈 AI 面试平台。填写目标岗位、难度和题量，可选关联简历。面试 Agent 会结合上下文逐轮提问，最后生成评分、优势和改进建议。刷新页面后可在面试记录中继续作答。

- **面试工作台** · 岗位和难度配置、3–8 道题、多轮回答和历史回看。
- **简历库** · 上传 PDF / UTF-8 TXT，下载原件、生成简历分析、为面试提供项目背景。文件最大 5 MB，PDF 最多 20 页，分析使用提取文本的前 12,000 字符。
- **知识库与简历评估** · 支持 Java 后端资料检索、出题与评分溯源，保存简历评估历史和改写建议。
- **AI Agent** · Spring AI ChatClient 读取岗位、简历和结构化会话状态，决定下一轮追问。出题时可调用岗位评价维度工具，结束后生成结构化报告。
- **数据存储** · MyBatis-Plus 读写 PostgreSQL，Flyway 初始化表结构。RustFS 通过私有 S3 桶保存简历原件。最后一次作答与报告任务在同一事务内保存，后台按会话版本提交结果。

参考 [InterviewGuide](https://github.com/Snailclimb/interview-guide) 的简历分析和模拟面试流程。

## Docker Compose 启动

需要 Docker 和 Docker Compose v2。Windows PowerShell：

```powershell
git clone https://github.com/zhouchang12331/ai-interview-lab.git
cd ai-interview-lab
if (!(Test-Path .env)) { Copy-Item .env.example .env }
docker compose up --build -d
docker compose logs -f app
```

应用启动后访问 [面试工作台](http://localhost:8080)。RustFS 控制台位于 [localhost:9001](http://localhost:9001)，S3 API 默认使用 9000。应用、数据库与对象存储端口默认只绑定本机。

如果端口已占用，可在 `.env` 调整对应的 `APP_PORT`、`REDIS_PORT`、`POSTGRES_PORT`、`RUSTFS_PORT` 和 `RUSTFS_CONSOLE_PORT`。

默认 `AI_MODE=auto`，启动时有密钥就使用 Spring AI，缺少密钥时进入演示模式。可用 `AI_MODE=demo` 强制使用本地规则，或用 `AI_MODE=openai` 要求启动时必须提供密钥。页面右上角显示当前模式。

### 接入模型

在 `.env` 中填写以下配置，再执行 `docker compose up -d --force-recreate app`。

| 变量 | 示例或取值 |
| --- | --- |
| `AI_MODE` | `openai` |
| `OPENAI_API_KEY` | 模型服务密钥 |
| `OPENAI_BASE_URL` | `https://api.openai.com` 或服务商的 OpenAI 兼容地址 |
| `OPENAI_MODEL` | `gpt-4o-mini` 或服务商模型名 |

兼容服务需要支持聊天和工具调用。基础地址可以包含末尾的 `/v1`，应用统一拼接 `/v1/chat/completions`。真实模型模式会把面试上下文和相关简历文本发给配置的模型服务。每道题按内容正确性（50 分）、推理与证据（30 分）、表达（20 分）评分，后端取各题平均分并四舍五入。模型响应缺题或分数越界时保留当前进度，可重试提交。

### 本地开发

在 IntelliJ IDEA 中打开项目根目录，等待 Maven 同步。启动 PostgreSQL、Redis 和 RustFS 后，选择顶部的 `InterviewLab 后端` 运行或调试。该配置从项目根目录读取 `.env`，服务地址为 [127.0.0.1:18083](http://127.0.0.1:18083/)。

使用 JDK 17+ 与 Maven 3.9+。执行 `docker compose up -d postgres rustfs redis`，再执行 `mvn spring-boot:run`。本机启动时从工作目录加载 `.env`，每行使用 `KEY=value`，值无需引号。修改后重启应用。端口随 `POSTGRES_PORT` 和 `RUSTFS_PORT` 变化，也可用 `JDBC_URL` 和 `RUSTFS_ENDPOINT` 指定完整地址。简历原件位于 RustFS 的 `interview-resumes` 桶，使用简历 ID 作为对象名。

前端位于 `src/main/resources/static`，由 Spring Boot 同源提供，无需构建前端依赖。

## Java 后端知识库

知识库使用向量与关键词混合检索，并支持可选的 HTTP 重排序。[架构和部署配置](docs/hybrid-rag.md) · [32 条题的真实模型评测](docs/hybrid-rag.md#真实模型评测)

首次升级执行 `docker compose up -d postgres rustfs redis`。Compose 使用 PostgreSQL 17 的 pgvector 镜像，沿用现有数据卷，Flyway 启用 `vector` 扩展。自建数据库需预装 pgvector，并允许迁移账号启用扩展。

填写聊天模型配置后，可另设 `OPENAI_EMBEDDING_MODEL`、`OPENAI_EMBEDDING_BASE_URL` 和 `OPENAI_EMBEDDING_API_KEY`。嵌入模型默认用 `text-embedding-3-small`，地址和密钥默认沿用聊天服务。启用知识库需要同时可用的聊天和嵌入 API。更换嵌入地址或模型后，需重新上传资料以建立可检索的索引。

1. 在「知识库」上传 Java、Spring、MySQL 或 Redis 资料并选择难度。支持 Markdown、UTF-8 TXT、DOC、DOCX 和含文字的 PDF，单文件上限 5 MB，PDF 最多 60 页。
2. 等文档显示「可用于出题」后回到「模拟面试」，选择相同难度，再从「出题依据」选择知识库主题。原件保存在 RustFS 的私有桶 `interview-knowledge`，文本和向量存入 PostgreSQL。应用按工作区、主题、难度和嵌入模型筛选，再按余弦距离排序。
3. 交卷后在「逐题评分」展开考点来源，查看文件名、页码或片段位置和原文。评分使用出题时随题保存的原文与考点。真实模型模式将上传文档的文本发送给配置的嵌入服务，并把检索到的片段发给聊天服务。

知识库 API 提供 `GET /api/knowledge`、`POST /api/knowledge`（multipart 字段 `file`、`topic`、`difficulty`）和 `GET /api/knowledge/{id}/file`。创建面试时可传 `knowledgeTopic`，省略时按岗位出题。

### 后台任务

面试交卷和知识文档上传后即可离开页面。重开面试记录或知识库可查看进度，失败时点击「重试」。删除面试会取消对应报告任务。简历评估仍在当前请求中完成。

- 本机开发使用 Redis 7，默认监听 `127.0.0.1:16379`。可设置 `REDIS_PORT` 或用 `REDIS_URL` 指向独立服务。不同数据库共用 Redis 时请为各应用配置不同的 `TASK_STREAM_PREFIX`。
- Flyway V6 创建 `async_task`。PostgreSQL 记录任务与到期时间，Redis Stream 只传任务 ID。报告和索引使用独立 Stream，每个应用实例各有一个消费者。未确认的投递在 10 秒后重试，已发送但迟迟未执行的任务在 2 分钟后可重新投递。
- 任务通过条件更新领取，租约 2 分钟，每 20 秒续租。过期任务重新入队，消费者使用 XAUTOCLAIM 回收未确认消息。结果和成功状态按执行令牌在同一事务中提交，再执行 XACK。发生宕机时外部模型调用可能重复，旧令牌无法写回结果。
- 临时错误在 5、15、45 秒后重试，超过上限转为失败。模型鉴权和文件格式错误可直接进入失败状态。SSE 订阅时返回最新状态，断线期间每 3 秒查询一次。
- 运行集成测试前配置专用空库 `RAG_TEST_JDBC_URL` 和 `TASK_TEST_REDIS_URL`，例如 `redis://127.0.0.1:26379`，再执行 `mvn verify`。测试会扫描该库的到期任务。

## 简历评估

在「简历库」点击「AI 评估」，选择 Java 后端目标级别。初级、中级和高级分别检索基础、进阶和挑战资料。报告包含岗位匹配、项目深度、成果证据和表达评分，并逐条对照简历原文与改写建议。建议引用知识库时可展开查看来源，引用会随报告保存。

每份简历可保留多次评估，默认打开最新一份。修改简历文件后请上传新版再评估。评估由聊天模型生成，当前工作区存在对应难度的知识资料时会使用嵌入模型检索。

## API

首次读取 `GET /api/workspace` 会建立当前浏览器的匿名工作区。后续请求携带浏览器 Cookie，写请求需加 `X-Workspace-Client: interview-lab`。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/api/workspace` | 工作区、最近 50 份简历与 50 场面试 |
| POST | `/api/resumes` | 上传简历，multipart 参数为 `file` |
| POST | `/api/resumes/{id}/analysis` | 生成或读取已有简历分析 |
| GET | `/api/resumes/{id}/file` | 下载原文件 |
| POST | `/api/interviews` | 创建面试，字段为 `role`、`difficulty`、`questionLimit`、可选 `resumeId` |
| GET | `/api/tasks/{id}` | 查询当前工作区任务，ID 与面试或文档相同 |
| GET | `/api/tasks/{id}/events` | SSE 订阅任务状态 |
| POST | `/api/tasks/{id}/retry` | 重试失败任务 |
| GET | `/api/knowledge/{id}` | 获取文档及索引状态 |
| GET | `/api/interviews/{id}` | 读取会话、问答和报告 |
| DELETE | `/api/interviews/{id}` | 删除当前工作区的一条面试记录及其问答和报告 |
| POST | `/api/interviews/{id}/answers` | 提交 `answer` 和当前 `revision`，返回更新后的会话 |

工作区 Cookie 有效期为 90 天。清除 Cookie 或换用其他浏览器会进入新的工作区。本版本面向本机练习，使用匿名工作区隔离记录。默认凭据用于本地开发。

## 贡献与许可

分支和发布流程见 [贡献指南](CONTRIBUTING.md)，各版本改动见 [更新日志](CHANGELOG.md)。

本项目采用 [MIT 许可证](LICENSE)。前端第三方素材和库的许可证位于 [素材目录](src/main/resources/static/assets)。
