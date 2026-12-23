# 混合知识检索

## 阶段一的代码核对

`ai-interview-lab` 与参照项目 `interview-guide` 是不同仓库。参照项目的 `RagEvaluationTest` 在评测 Profile 加载 `rag-eval/fixtures`，创建临时知识库并向量化。生产知识文档走上传和异步向量化链路。`InterviewSkillService` 从 `skills/_shared/references` 读取技能引用，供出题和评估 Prompt 使用。两套内容保持独立。本项目的生产检索范围由当前工作区上传的资料决定。

本项目改造前的路径如下。

```mermaid
flowchart LR
    Upload["上传文档"] --> Split["定长切块"]
    Split --> Embed["Spring AI Embedding"]
    Embed --> DB["pgvector 按元数据过滤后精确排序"]
    DB --> Question["出题并保存引用和评分要点"]
    Question --> Score["评分沿用出题时的引用快照"]
    DB --> Resume["简历评估"]
```

旧切分以约 900 字符为界，择近处换行，缺少标题层级及重叠。旧查询只做向量排序，面试出题查询还偏重上一题。评分已经保存原题引用和评分要点，这部分继续作为主要证据。

## 新检索流程

```mermaid
flowchart LR
    Q["业务查询与作用域"] --> V["Spring AI Embedding + pgvector"]
    Q --> T["关键词规范化 + PostgreSQL GIN 全文检索"]
    V --> F["按文档 ID 和序号做 RRF"]
    T --> F
    F --> R["可选 HTTP Reranker"]
    R --> K["按最终 Top K 截取"]
    R -. "超时或响应无效时使用 RRF 排名" .-> K
    K --> P["现有出题、评分或简历评估 Prompt"]
```

- `KnowledgeFile` 和 `MarkdownSections` 识别 Markdown 标题及围栏代码块。片段不跨章节，优先按段落或句子切分；超长连续文本保留 96 字符重叠。新片段同时保存标题路径、文档名、序号和位置，知识类别、难度和所有者仍来自文档表。
- `KnowledgeRetrievers` 执行两个独立 SQL 搜索。向量路复用现有 Embedding。迁移添加默认 1536 维的部分 HNSW 索引；其他维度走精确余弦检索；HNSW 结果在作用域过滤后不足 Top K 时回查精确结果。近似索引仍可能漏掉部分相关片段，可用 `RAG_ANN_ENABLED=false` 做精确诊断。
- 关键词路使用 PostgreSQL `simple` 词典、GIN 和 `ts_rank`。SQL 对查询与文档做同样的 NFKC、大小写和标点规范化，保留字母数字术语，对连续汉字生成双字片段。`@Transactional` 与 `MyBatis-Plus` 会作为完整归一化词匹配。它属于 PostgreSQL 全文排序。ParadeDB 的 BM25 需要安装和维护额外扩展，当前规模选用现有 PostgreSQL 能力。[PostgreSQL 全文检索](https://www.postgresql.org/docs/current/textsearch-controls.html) · [ParadeDB](https://docs.paradedb.com/)
- `KnowledgeRetrievalService` 负责并行召回。单路故障时保留可用结果，`RrfMerger` 以 `1/(k+rank)` 为每路贡献，同片段跨路累加，同一路的重复记录只算一次。
- `KnowledgeReranker` 在 RRF 后精排。推荐先评估多语言交叉编码器 `BAAI/bge-reranker-v2-m3`。配置 Cohere 风格的 HTTP 兼容服务即可，应用不负责模型部署。超时、非 200、缺失或重复索引等异常会记录并退回 RRF，不记录查询本文或密钥。[BGE 模型说明](https://bge-model.com/tutorial/5_Reranking/5.2.html)
- 出题按岗位、已选技术主题、难度、简历技术词和历史覆盖情况选考点，优先使用未引用片段。评分以原题、考点和出题快照为第一依据，回答中与原题重合的技术词可入召回查询，其他抽取的技术词仅供重排序。补充证据按题分组，检索失败时沿用快照。报告字段和分值权重保持原 API 契约。

## 配置与部署

`V5__hybrid_knowledge_search.sql` 增加章节路径、由旧文本自动生成的全文检索列及两个索引。旧片段保留，部署时无需重新生成已有向量。若旧文档需获得新的章节结构，重新上传原文件即可。全量回填和建索引会扫描原表，已有大量片段的实例应安排迁移窗口。

启动当前 Compose 服务即可由 Flyway 执行迁移。独立启动请使用带 pgvector 的现有 PostgreSQL。运行时依赖维持原有技术栈，本次只新增测试范围的 `spring-boot-starter-test`。

| 配置 | 默认 | 用途 |
|---|---|---|
| `RAG_HYBRID_ENABLED` / `RAG_ANN_ENABLED` | `true` / `true` | 关闭混合或近似检索 |
| `RAG_VECTOR_TOP_K` / `RAG_KEYWORD_TOP_K` | `20` / `20` | 两路候选数 |
| `RAG_RRF_K` | `60` | 排名融合常数 |
| `RAG_RERANK_TOP_K` / `RAG_FINAL_TOP_K` | `12` / `6` | 精排候选上限与返回数量 |
| `RAG_RERANK_URL` / `RAG_RERANK_API_KEY` | 空 | 完整的 HTTP 重排序地址和可选密钥 |
| `RAG_RERANK_MODEL` | `BAAI/bge-reranker-v2-m3` | 服务端可识别的模型名称 |
| `RAG_RERANK_CONNECT_TIMEOUT` / `RAG_RERANK_TIMEOUT` | `2s` / `4s` | 连接与请求超时 |

重排序请求包含 `model`、`query` 和 `documents`。响应为 `results` 数组，每项包含对应请求位置的零起始 `index` 和 `relevance_score`，按候选集合完整返回。启用远程服务后，候选知识片段会发送到配置地址。

## 评测

`mvn verify` 运行单元测试。设置 `RAG_TEST_JDBC_URL` 后运行实际 PostgreSQL 集成测试，GitHub Actions 使用独立的 pgvector 服务。默认测试数据库用户名和密码均为 `rag_test`，可用 `RAG_TEST_JDBC_USER`、`RAG_TEST_JDBC_PASSWORD` 覆盖。

参照语料评测直接读取本地 `interview-guide/app/src/test/resources/rag-eval`，仅加载 `dataset-v1.jsonl` 和两份 fixture。知识库外样本不纳入排序指标。正例按标注锚点与本项目实际索引的片段匹配。三组比较使用同一语料、同一查询和同一 Embedding，按 Recall@K、Precision@K、MRR@K、nDCG@K 计算。报告按总体、dev、holdout 和题型分组，并列出未匹配锚点和实际执行精排的查询数。

```powershell
$env:RAG_TEST_JDBC_URL = 'jdbc:postgresql://127.0.0.1:25432/rag_test'
$env:RAG_EVAL_CORPUS = '本地 interview-guide 仓库/app/src/test/resources/rag-eval'
$env:RAG_EVAL_EMBEDDING_URL = '你的 OpenAI 兼容 Embedding 服务地址'
$env:RAG_EVAL_EMBEDDING_MODEL = '实际嵌入模型名'
mvn '-Dtest=ExternalRagEvaluationTest' test
```

使用独立测试库。真模型配置可从 `.env.rag-eval.example` 复制到被 Git 忽略的 `.env.rag-eval`，设置语料目录和两个密钥后，在 PowerShell 加载评测变量：

```powershell
Get-Content .env.rag-eval | ForEach-Object {
    if ($_ -match '^(RAG_[A-Z0-9_]+)=(.*)$') {
        [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process')
    }
}
mvn '-Dtest=ExternalRagEvaluationTest' test
```

评测单独执行纯向量，按样本交替执行纯向量与混合链路的顺序。RRF 和精排复用同一次双路召回，记录三条链路 P50/P95。耗时为本机墙钟时间，含模型网络调用，排除文档建索引和最终聊天生成。报告同时记录成功精排与回退次数，打开 `RAG_EVAL_REQUIRE_RERANK` 时任何缺失引用标签或精排回退都会让验证失败。默认 JSON 写入 `target/rag-evaluation/external.json`，可用 `RAG_EVAL_OUTPUT` 单独指定。

使用 `node scripts/rag-eval-fixture.mjs` 可启动本机的哈希嵌入和词匹配精排接口，以验证评测协议及流程。此时将嵌入地址设为 `http://127.0.0.1:18191`，重排序地址设为 `http://127.0.0.1:18191/rerank`。

### 真实模型评测

2026 年 12 月 23 日使用 PostgreSQL 17 + pgvector 和硅基流动 API 完成一次对照评测。三组共用 `BAAI/bge-m3` Embedding，精排组用 `BAAI/bge-reranker-v2-m3` 重排 RRF 的前 12 个候选。两路检索各取前 20 个候选，RRF 的 k 为 60。

32 条知识库内问题参加排序评测，8 条库外问题排除。全部 32 条精排成功，未触发降级，标注锚点均匹配。

| 检索方式 | Recall@5 | Precision@5 | MRR@5 | nDCG@5 | P50 | P95 |
|---|---:|---:|---:|---:|---:|---:|
| 纯向量 | 95.31% | 22.50% | 0.9219 | 0.9196 | 139.7 ms | 219.6 ms |
| 向量 + 关键词 → RRF | 95.31% | 22.50% | 0.8656 | 0.8798 | 129.0 ms | 184.1 ms |
| RRF → BGE 精排 | **98.44%** | **23.13%** | **0.9531** | **0.9533** | 360.2 ms | 461.2 ms |

RRF 找回纯向量遗漏的 `fact-09`，同时将 `para-06` 的相关片段排出前五。BGE 精排后，两题的相关片段都进入前五。相较纯向量，精排的 Recall@5 提高 3.13 个百分点，P95 增加 241.6 ms。精排阶段本身的 P50 为 222.2 ms，P95 为 328.6 ms。

延迟取自本机的单轮运行，包含数据库查询和模型 API 调用，排除文档入库与 LLM 生成。出题和评分质量需另行评估。

### 模拟接口验证

参照语料有 32 条可标注的知识库内样本，8 条库外问题排除在排序指标之外。以下使用 PostgreSQL 17 + pgvector 和本地评测服务，Embedding 为确定性哈希向量，精排为词项匹配。三组对照复用同一批片段，未匹配锚点为 0。

| 策略 | Recall@5 | Precision@5 | MRR@5 | nDCG@5 |
|---|---:|---:|---:|---:|
| 向量单路 | 0.6875 | 0.1625 | 0.6120 | 0.6079 |
| 向量 + 关键词 + RRF | 0.9219 | 0.2188 | 0.7422 | 0.7728 |
| RRF + 评测接口重排序 | 0.8906 | 0.2125 | 0.7865 | 0.7989 |


## 文件清单

| 范围 | 文件 |
|---|---|
| 切分与入库 | `KnowledgeFile.java`、`MarkdownSections.java`、`KnowledgeBase.java` |
| 检索与融合 | `KnowledgeRetrievers.java`、`KnowledgeRetrievalService.java`、`RrfMerger.java`、`KnowledgeReranker.java` |
| 出题与评分 | `InterviewRetrievalQueries.java`、`WorkspaceController.java`、`InterviewAgent.java`、`SpringAiInterviewAgent.java` |
| 配置与迁移 | `RagProperties.java`、`InterviewLab.java`、`application.yml`、`.env.example`、`compose.yaml`、`V5__hybrid_knowledge_search.sql` |
| 测试与评测 | `pom.xml`、`.github/workflows/ci.yml`、`src/test/java/cn/interviewlab/*Rag*Test.java`、`KnowledgeFileTest.java`、`KnowledgeRerankerTest.java`、`HybridRetrievalTest.java`、`RagEvalMetrics.java`、`RagTestDatabase.java`、`scripts/rag-eval-fixture.mjs` |
