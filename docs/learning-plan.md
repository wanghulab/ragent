# Ragent 学习计划（评测驱动 · 分阶段）

> 分支：`develop`（上游 1.1.x，四模块：framework / infra-ai / bootstrap / mcp-server）
> 目标：从单文档跑通，到逐层叠加检索能力，每一步都能用数字说清"变好还是变差"。
>
> **本文件记"路线与结论"，每次进展的流水记在 [`docs/progress-log.md`](progress-log.md)**（倒序，最新在上）。

---

## 一、环境体检结论（实测，非推断）

| 组件 | 位置 | 状态 | 结论 |
|---|---|---|---|
| PostgreSQL | sop-18:5432 | 连通，schema 已升级 | 已补 `mime_type` 等列（见 B1）；261202 又补了 3 个漏跑的升级脚本 |
| Redis | sop-18:6379 | 连通 | 正常 |
| RocketMQ | sop-18:9876 / 10911 | 已升级到 5.3.2 | 事务消息验证通过（见 B2） |
| MinIO (S3) | sop-18:9002 | 连通，两个桶已就绪 | 后端在开发机运行，`endpoint` 必须写 sop-18，写 localhost 会启动失败（见 B6） |
| **Embedding 凭据** | 百炼 text-embedding-v3 | **可用（1024 维）** | 见 B5，SiliconFlow 无 key，改用百炼并在代码里补了缺失的客户端 |
| Elasticsearch | sop-18:9200 | 连通，**无 IK 插件** | `ik_max_word` 不可用；阶段 2 先用 `standard` 分析器跑对照 |
| LightRAG / Neo4j | sop-18:9621 / 7474 | **未部署** | 阶段 4 无法开始 |
| 后端 | localhost:9090 | 已启动，登录正常 | `admin` / `admin`；用 `java -jar bootstrap/target/bootstrap-0.0.1-SNAPSHOT.jar` 起 |
| 前端 | localhost:5173 | 未启动 | 代理 `/api` → 9090 |

---

## 二、阻塞清单

> 状态速览：B1 ✅ · B2 ✅ · B5 ✅ · B6 ✅ ｜ B3 部分可用（无 IK，降级 standard 先行）｜ B4 ❌ 待部署
> 261202 的结论：**入库链路与检索基线已经跑通**，剩下 B3/B4 都属于"能力叠加"，不影响现有实验。

### B1. 数据库 schema 落后于代码 ★最高优先级 —— ✅ 已修复

**现象**：上传文档报 `column "mime_type" of relation "t_knowledge_document" does not exist`

**原因**：sop-18 的 `ragent` 库是用某个旧版 `schema_pg.sql` 初始化的，缺少 v1.1.0 期间新增的列。

**已执行**：`260730_ingestion_kernel.sql`（11 条语句全部成功）
- 新增：`t_knowledge_document.mime_type`、`t_knowledge_document.ingestion_spec`、`t_knowledge_chunk.embedding_text`、`t_knowledge_document_chunk_log.parse_profile`
- 删除：`t_knowledge_document.chunk_strategy`、`chunk_config`、`t_knowledge_document_chunk_log.chunk_strategy`（旧列，136 行数据随之丢弃，1.1.x 代码已不再使用）
- 验证：分块日志出现 `解析完成 ... mime=text/x-web-markdown 解析器=Markdown blocks=62`

> 若后续仍报缺列，按 `resources/database/README.md` 约定继续跑 `upgrades/v1.1.0/` 里剩余脚本。

**261202 补充**：B1 当时只跑了 `260730_ingestion_kernel.sql`，库里还缺三处，已补跑：
- `260722_02_message_recommendation_context.sql`：`t_message` 的 `recommended_questions` / `retrieved_chunks` / `reply_to_message_id` / `message_status`
- `260725_intent_multi_collections.sql`：`t_intent_node.collection_names`（**影响最大的一个**）
- `260803_agent_profile.sql`：`t_agent_profile` / `t_agent_prompt` 两张表

> 为什么 `collection_names` 最要紧：缺列时 `IntentNodeMapper` 查询直接抛 SQL 异常，`IntentResolver`
> 只打一条 ERROR「子问题意图分类失败，降级为空意图」就继续跑——检索照常返回结果，但意图收窄完全失效。
> **这类"缺列但链路不报错"的故障最容易被误读成检索效果差**，查基线前先扫一遍日志里的 SQL 异常。

> 含 `$prompt$` 美元引用的脚本不能用「按分号切分」的方式执行，会切碎字符串；本次用 JDBC 整文件 execute 提交。

### B2. RocketMQ 事务消息不兼容 —— ✅ 已修复

**现象**：删除知识库 / 触发分块失败，日志：
```
MQBrokerException CODE: 1 DESC: java.lang.NullPointerException
  MessageExt.socketAddress2ByteBuffer(MessageExt.java:77)  BROKER: sop-18:10911
```

**原因**：broker 镜像是 `apache/rocketmq:5.2.0`，而 spring-boot-starter 2.3.5 带入的 client 是 **5.3.2**。5.3.x client 向 5.2.0 broker 发事务消息时，broker 侧拿不到 socket address 而 NPE。

**已执行**：`/opt/ragent/docker-compose.yml` 里 namesrv 与 broker 镜像升级到 `apache/rocketmq:5.3.2`，容器内 conf 路径同步改为 `rocketmq-5.3.2`，`docker compose up -d` 重建。
- 备份：`/opt/ragent/docker-compose.yml.bak.20261201`
- 验证：`The broker[broker-a, sop-18:10911] boot success`
- 验证：日志 `事务消息发送结果: SEND_OK, 本地事务状态: COMMIT_MESSAGE`，消费者正常消费

> 为什么必须修：`startChunk` 和 `deleteKnowledgeBase` 都走 `messageQueueProducer.sendInTransaction`，不修则文档永远停在 `pending`。修复前库里已积压 **123 个 pending 文档**，可在此后重新触发分块。

### B3. Elasticsearch 缺 IK 分词插件（阶段 2 前修复）

sop-18 的 ES 是 **8.11.0**，`_cat/plugins` 为空。配置要求 `ik_max_word` / `ik_smart`。

- 首选：装 IK **8.11.0**（版本必须与 ES 主版本严格一致）后重启 ES
- 备选：把 `rag.keyword.es.analyzer` 临时改成 `standard` 先跑通——中文会被切成单字，但**这本身就是一个很好的对照实验**（分词器对关键词召回的影响）

> 该 ES 集群上已有别人的索引 `sop-analyzer-vector`（4658 条），项目的索引是 `rag_keyword_store`，不冲突，勿动他人数据。

### B4. LightRAG / Neo4j 未部署（阶段 4 前修复）

`resources/docker/graphrag/lightrag-neo4j-stack.compose.yml` 是现成的编排，部署后把 `rag.graph.lightrag.base-url` 指向它。

### B5. Embedding 无可用凭据 —— ✅ 已解决（改用百炼 text-embedding-v3，1024 维）

**原现象**：分块跑到 embedding 阶段失败 `All Embedding model candidates failed: siliconflow API密钥缺失`。

**261202 实测**（直接打百炼 `/compatible-mode/v1/embeddings`，逐模型验证）：

| 候选 | 结果 | 结论 |
|---|---|---|
| siliconflow `Qwen/Qwen3-Embedding-8B` | 环境变量/配置文件均无 key | 不可用 |
| bailian `text-embedding-v4`（1536 维） | `AllocationQuota.FreeTierOnly`（免费额度耗尽），1024 维也一样 | 不可用 |
| bailian `text-embedding-v3`（≤1024 维） | ✅ 可用 | **采用** |
| bailian `BAAI/bge-m3` | 404 `model_not_found` | 不可用 |
| bailian `text-embedding-v2`（1536 维） | 可用，但单条上限约 2048 token | 备选（见下） |

**还发现一个代码缺陷**：`infra-ai` 原来只有 ollama / siliconflow / aihubmix 三个 EmbeddingClient，配置里写
`provider: bailian` 的候选在运行期根本找不到客户端。已新增
`infra-ai/.../infra/embedding/BailianEmbeddingClient.java`，并在 `application.yaml` 给 bailian 补
`endpoints.embedding: /compatible-mode/v1/embeddings`——**这是"百炼通道一直失败"的真正原因，不是 key 的问题**。

**采用了什么**：`rag.default.dimension: 1024` + 百炼 `text-embedding-v3`，并执行
`upgrades/v1.1.0/261202_embedding_dim_1024.sql` 把 `t_knowledge_vector.embedding` 迁到 `vector(1024)`。

**代价（都要知道）**：
1. 旧 105 条 1536 维向量无法转换，已备份到 `t_knowledge_vector_bak1536` 后清空；这批向量对应的模型已不可用，本来也算不出来。
2. 向量空间从 Qwen3-Embedding-8B 换成 text-embedding-v3，**中文语义检索质量会有差距**（v3 是通用多语种模型，不是专门的中文强化版）。
3. 阶段 4 的 LightRAG 也要把 `EMBEDDING_DIM` 设成 1024，否则图谱通道的向量语义和主链路不一致。
4. 日后若拿到 SiliconFlow key 想换回 1536：改 `rag.default.dimension` + 重建向量列 + **全部重新向量化**。
   所以这个决定**必须在阶段 6 全量入库（9143 篇）之前定稿**，全量之后再换代价极大。

**为什么没选 text-embedding-v2（1536 维、免迁移）**：它单条只支持约 2048 token，而当时库里遗留分块
p95 已到 5425 字符、最大 7360 字符，约三分之一会直接报错；要么截断（静默丢内容），要么按维度迁移。
本次迁移后新分块被切成最大 1600 字符（block-aware 分块器的实际表现），所以**事后看 v2 也能跑通 markdown**，
但 PDF/Word 走 MinerU 时单块可能更长，v3 的 8192 token 上限更稳。

### B6. MinIO endpoint 写成 localhost 导致后端启动即失败 —— ✅ 已修复

后端跑在开发机上，MinIO 在 sop-18，而 `application.yaml` 里 `rag.storage.s3.endpoint` 是
`http://localhost:9002` → `storageInitializer` 初始化时 `Connection refused`，Spring 容器直接启动失败：

```
Error creating bean with name 'storageInitializer'
Caused by: SdkClientException: Unable to execute HTTP request: Connect to localhost:9002 failed: Connection refused
```

已改为 `http://sop-18:9002`。**判断口径**：`spring.datasource.url` 用的是 `sop-18`，MinIO 却写 `localhost`，
两处不一致就是信号。

---

## 三、三条实验原则

1. **一次只改一个变量**。改两个开关，效果变化就无法归因。
2. **标尺先立**。同一套问题、同一份已入库数据、同一 topK、同一模型，只切被测开关。
3. **入库只做一次**。检索侧的多组对比复用同一份数据——**关掉向量通道并不会让入库省掉 embedding**，`RelationalChunkSink` 每次写入都会算向量并落 `embedding_text`。

---

## 四、阶段路线

### 阶段 0：建立观察能力（半天）

| 项 | 内容 |
|---|---|
| 目标 | 知道一次问答内部发生了什么，再谈效果 |
| 操作 | 前端登录 → 传 1 个文档 → 分块 → 问 3 个问题；打开后台 **Traces** 页面看链路 |
| 验收 | 能说出「改写的 query 是什么 / 命中哪个意图 / 召回几条 / 各通道各贡献几条 / 耗时多少」 |
| 代码 | `bootstrap/.../rag/service/pipeline/StreamChatPipeline.java`（一次请求的完整链路） |

### 阶段 1：单文档跑通 + 建立基线 —— ✅ 已完成（261202）

| 项 | 内容 |
|---|---|
| 目标 | 单文档完整走通 upload → chunk → 检索；拿到第一份基线数字 |
| 前置 | **B1、B2 必须修完** |
| 操作 | `.\scripts\ingest-one-doc.ps1 -FilePath "data\help-center\product\产品数据管理\研发物料.md" -KbName "learn-demo" -CollectionName "learn_demo"` |
| 验收 | ✅ 文档状态 `success`，`chunkCount=10`；`/rag/eval` 能召回该文档的 chunk |
| 记录 | 见下表 |
| 代码 | `KnowledgeDocumentServiceImpl`（上传与分块编排）、`IngestionEngine`（节点 DAG） |

**单文档实测（研发物料.md，24.1 KB / 281 行）**：

| 项 | 数值 |
|---|---|
| 分块耗时 | 1.7 s（异步：upload 落对象存储 → 投 MQ → 消费端分块） |
| chunk 数 | 10 |
| chunk 字符数 | 最小 566 / 平均 942 / 最大 1600 |
| 检索耗时 | 705 ms（含改写 + 意图 + 向量召回 + RRF + rerank） |
| 召回条数 | 10（topK=10 打满） |

> 一个和预期不同的点：24.1 KB 的文档只切成 10 块（不是 62 块）。62 是**解析出的 block 数**，
> block-aware 分块会把相邻同类 block 合并到约 1600 字符上限，所以"块数 ≪ block 数"是正常的。

**之后扩到整目录**（为三层评测集提供语料）：

```
.\scripts\ingest-folder.ps1 -Folder "data\help-center\product\产品数据管理" `
  -KbName "learn-demo" -CollectionName "learn_demo" -SkipIfExists
```

| 项 | 数值 |
|---|---|
| 文档数 | 51 篇（395.6 KB） |
| 成功 / 跳过 / 失败 | 50 / 1 / 0 |
| 产出 chunk | 184（加上单文档的 10 条共 194） |
| 平均分块耗时 | 1.5 s/篇 |
| 向量 | 194 条，`vector_dims=1024` |

### 阶段 2：关键词通道（1~2 天）

| 项 | 内容 |
|---|---|
| 目标 | 拿到「只用关键词」的基线，并与向量通道对比 |
| 前置 | **B3**（IK 插件）；拿不到 IK 时先用 `analyzer: standard` 跑，见下 |
| 配置 | `rag.keyword.type: es` + `rag.search.channels.keyword.enabled: true`（**必须成对改**，只改一个启动会 fail-fast 报错） |
| 实验 | A（仅 vector）vs B（仅 keyword）vs C（两者都开，RRF 融合） |
| 验收 | ES 索引 `rag_keyword_store` 生成；同一问题在 A/B/C 下召回的 chunk 集合有差异 |
| 记录 | 三组的 recall@10 / precision@10 / MRR / 延迟；看 `ChannelAttribution` 日志里各通道贡献 |
| 代码 | `EsKeywordIndexService`（索引与分词）、`MultiChannelRetrievalEngine`（并行调度）、`FusionPostProcessor`（RRF） |

> **B3 的现实约束**：ES 在 sop-18 上，装 IK 插件需要容器内文件权限，本轮拿不到那台机器的 shell。
> 折中方案：`rag.keyword.es.analyzer: standard` + `search-analyzer: standard`。中文会被切成单字，
> BM25 的 tf 统计仍然成立，召回集合和排序都会明显变差——**这本身就是一组对照实验**：
> 同一套问题下 `standard` vs `ik_smart` 的差异，就是"分词器对关键词通道值多少钱"。
> 装好 IK 之后把这两行改回去，再跑一遍同 tag 的评测即可对比。

### 阶段 3：Rerank 的增益（1 天）

| 项 | 内容 |
|---|---|
| 目标 | 单独隔离 rerank 的贡献（很容易被误算进融合增益里） |
| 配置 | `rag.rerank.enabled: true/false` 切换，其余不动 |
| 实验 | C（无 rerank）vs D（有 rerank） |
| 验收 | nDCG@10 / MRR 有明显变化；能解释 RRF 与 Rerank 各自解决什么问题 |
| 记录 | 四项指标 + 延迟增量（rerank 是有成本的） |
| 代码 | `RerankPostProcessor`、`ChatTierConfigValidator`（启动期配置校验，fail-fast 的典型） |

**261202 已跑出第一份 rerank 对照**（语料：learn_demo 51 篇 / 194 chunk，只有向量通道，关键词通道未开）：

| 指标 | rerank 开 | rerank 关 | 变化 |
|---|---|---|---|
| doc_recall@10 | 1.000 | 1.000 | 0（召回池本来就够，rerank 不改召回） |
| doc_precision@10 | 0.279 | 0.159 | **+0.120** |
| chunk_precision@10 | 0.496 | 0.436 | +0.060 |
| MRR | 0.918 | 0.851 | **+0.067** |
| nDCG@10 | 0.895 | 0.874 | +0.021 |
| p50 延迟 | 1918 ms | 1652 ms | **+266 ms** |
| p95 延迟 | 2790 ms | 2435 ms | +355 ms |

> 读法：rerank 不动召回（recall 一样），只重排前 20 条里的顺序，所以**收益体现在 MRR / precision 上，
> 代价是每条请求多 ~270 ms**。日志里能直接看到这一步：`送入 Rerank: 20 个` → `输出: 10 个`。

> 切换方式：`java -jar ... --rag.rerank.enabled=false` 即可覆盖配置，不用改文件、不用重新打包。

### 阶段 4：知识图谱（2~3 天）

| 项 | 内容 |
|---|---|
| 目标 | 验证图谱通道在多跳/关系型问题上的增益 |
| 前置 | **B4**（部署 LightRAG + Neo4j） |
| 配置 | `rag.graph.type: lightrag` + `rag.search.channels.graph.enabled: true` |
| 实验 | D vs E（加图谱）；重点看「跨文档、需要串联关系」的问题 |
| 验收 | Neo4j 里能看到实体与关系；图谱通道在关系型问题上召回优于 A/B |
| 记录 | 同套指标 + 图谱通道单独贡献 + 延迟（图谱一定更慢，要量化代价） |
| 代码 | `GraphSyncingVectorStoreService`（写向量时同步图谱）、`GraphSearchChannel` |

### 阶段 5：工程化专项（穿插或集中 2 天）

不必串在最后，建议在阶段 2~4 中顺带读。带着一个问题读：**「这层去掉会出什么故障？」**

| 主题 | 类 | 位置 |
|---|---|---|
| 并发线程池 | `ThreadPoolExecutorConfig` | `bootstrap/.../rag/config/` |
| 分布式限流排队 | `FairDistributedRateLimiter` | `bootstrap/.../rag/service/ratelimit/` |
| 模型熔断三态 | `ModelHealthStore` | `infra-ai/.../infra/model/` |
| 首包探测切换 | `LlmFirstPacketProbe` / `RoutingLLMService` | `infra-ai/.../infra/chat/` |
| 模型选路 | `ModelSelector` | `infra-ai/.../infra/model/` |
| 消费幂等 | `IdempotentConsumeAspect` | `framework/.../framework/idempotent/` |
| 人工兜底（反问澄清） | `IntentGuidanceService` | `bootstrap/.../rag/core/guidance/` |
| 配置 fail-fast | `RetrievalChannelConfigValidator` / `ChatTierConfigValidator` | `bootstrap/.../rag/config/validation/` |

### 阶段 6：全量入库 + 回归（最后）

9143 个文档、104.9 MB，只有在前面所有结论都稳定后再做：

1. 先挑一个子目录（如 `help-center/product/B2B服务/`，34 个文件）验证批量流程
2. 再分目录批次入库，用 checkpoint 断点续传
3. 并发不要超过 **10**（后端上传信号量 `maxConcurrent=10`）
4. 入库完成后，用同一套评测集回归，确认大规模数据下结论不变（数据量变化会让 RRF 的 `rrf-k`、`recall-budget` 需要重新调参）

---

## 五、演示文档：研发物料

`data/help-center/product/产品数据管理/研发物料.md`（24.1 KB / 281 行）

选它的理由：

| 维度 | 情况 | 用途 |
|---|---|---|
| 结构 | 32 个标题：功能概述 / 重要概念 / 业务流程 / 关键特性 / 先决条件 / 字段说明 | 验证 block-aware 分块是否保留章节路径 |
| 正文 | 82 个自然段 | 向量语义检索有东西可测 |
| 表格 | 96 行（字段说明） | 关键词精确匹配有东西可测 |
| 实体关系 | 物料 → BOM → 零部件 → 版本版次 → 生命周期模板 | 阶段 4 图谱有真实关系可抽 |
| 图片 | 仅 1 张 | 不会卡在视觉解析 |

对比落选者：`采购发票.md`（41 KB，流程性强、实体弱）、`配置迁移.md`（52 KB，环境配置手册，抽象名词多，图谱阶段效果会差）。

---

## 六、评测集与指标

### 建评测集（阶段 1 结束时完成）

30 条问题，分三层：
- 15 条：能唯一定位到某篇文档（考察精确召回）
- 10 条：需要跨文档 / 多跳（考察融合与图谱）
- 5 条：**应该召回不到**（考察"该不该答"，比"答得对不对"更接近生产）

`reference` 用**文件名去扩展名**——代码里的解析链路是 `chunkId → 雪花docId → doc_name 剥后缀`，所以 `研发物料.md` 对应 `研发物料`。

### 数据来源

项目自带评测接口（`ragent.eval.enabled: true`）：

```
GET /api/ragent/rag/eval?question=研发物料类型是什么
```

返回 `retrievedDocIds` / `retrievedChunkIds` / `retrievedContexts` / `latencyMs`。它**只检索、不生成**，指标由外部脚本算——这是刻意设计，方便做消融。

### 建脚本（阶段 1 之后）

一个脚本读 `evals/cases.json`，逐条打 `/rag/eval`，算：

| 指标 | 看什么 |
|---|---|
| `context_recall@10` | 漏检 |
| `context_precision@10` | 误检 |
| `MRR` / `nDCG@10` | 排序质量（rerank 有没有用） |
| P95 延迟 | 工程代价 |
| 通道贡献 | `ChannelAttribution` 日志：融合后每条证据来自哪个通道 |

### 第一份基线（261202，learn_demo 51 篇 / 194 chunk / 向量通道 + rerank）

```
python scripts/eval_retrieval.py --tag A-vector-rerank-on
```

| 指标 | 数值 | 怎么读 |
|---|---|---|
| doc_recall@10 | 1.000 | 25 条正样本全部命中，**这一层已经没有提升空间，说明语料小、问题也太"贴脸"** |
| doc_precision@10 | 0.279 | top-10 文档里只有 28% 是参考文档，大量近邻文档混进来 |
| chunk_precision@10 | 0.496 | top-10 chunk 里约一半属于参考文档 |
| MRR | 0.918 | 参考文档基本都排第 1 |
| nDCG@10 | 0.895 | 排序质量已经不错 |
| **negative_false_positive_rate** | **1.000** | **5 条不该答的问题，全部召回了 10 条 chunk** |
| p50 / p95 延迟 | 1918 / 2790 ms | 含改写 LLM + 意图 + 向量召回 + RRF + rerank |

> 最值得先修的一条：**负样本零过滤**。现在的链路没有任何相关性阈值，`topK=10` 就是打满 10 条，
> 所谓"不该答"完全靠 LLM 在生成阶段自觉。这正是本节开头说的"比答得对不对更接近生产"的问题——
> 下一步应该看 `RecallBudget` / rerank 分数分布，给出一条"低于某分就不进上下文"的阈值。
>
> 评测集本身也要加难：recall=1.0 说明这 25 条正样本对当前语料太容易，等阶段 2 开关键词通道、
> 阶段 3 调 fusion 参数时，需要更难的近义/跨章节问法才能区分出差异。

---

## 七、配置开关速查

| 开关 | 当前值 | 阶段 | 备注 |
|---|---|---|---|
| `rag.vector.type` | `pg` | — | pgvector，不需要 Milvus |
| `rag.default.dimension` | `1024` | 全部 | **与 `ai.embedding` 默认模型输出维度强绑定**，改了必须迁移向量列 |
| `rag.search.channels.vector.enabled` | `true` | 0-6 | |
| `rag.keyword.type` | `none` | 2 | 改 `es` |
| `rag.search.channels.keyword.enabled` | `false` | 2 | 必须与上行成对改 |
| `rag.keyword.es.analyzer` | `ik_max_word` | 2 | 无 IK 时临时改 `standard`（见 B3） |
| `rag.rerank.enabled` | `true` | 3 | 切换做 C/D 对比；命令行 `--rag.rerank.enabled=false` 可覆盖 |
| `rag.graph.type` | `none` | 4 | 改 `lightrag` |
| `rag.search.channels.graph.enabled` | `false` | 4 | 必须与上行成对改 |
| `rag.search.fusion.strategy` | `rrf` | 3 | |
| `rag.search.fusion.rrf-k` | `20` | 3 | 调低让头部更陡 |
| `rag.search.fusion.rerank-candidate-limit` | `40` | 3 | RRF 后送 rerank 的池子 |
| `rag.search.default-top-k` | `10` | 全部 | 最终进 LLM 条数 |
| `rag.search.recall-budget` | `20` | 全部 | 每通道召回条数 |
| `rag.search.fusion.channel-weights` | vector 1.0 / keyword 1.0 / graph 0.8 | 2-4 | 融合权重 |
| `ragent.eval.enabled` | `true` | 1-6 | 评测接口开关 |

**所有通道开关都在启动期装配，改完必须重启后端。**

---

## 八、工具

| 脚本 | 用途 |
|---|---|
| `scripts/ingest-one-doc.ps1` | 单文档入库（登录 → 建库/复用 → 上传 → 触发分块 → 轮询状态 → 检索自检），逐步打印中间状态 |
| `scripts/ingest-folder.ps1` | 整目录批量入库（登录/建库只做一次，逐篇记录 chunk 数与耗时，失败不中断，产出 CSV 明细） |
| `scripts/eval_retrieval.py` | 检索评测：读 `evals/cases.json`，逐条打 `/rag/eval`，算 recall/precision/MRR/nDCG/延迟，结果落 `evals/runs/*.json` |

```powershell
# 单文档（带全过程打印，适合第一次跑）
.\scripts\ingest-one-doc.ps1 `
  -FilePath "data\help-center\product\产品数据管理\研发物料.md" `
  -KbName "learn-demo" `
  -CollectionName "learn_demo"

# 整目录
.\scripts\ingest-folder.ps1 -Folder "data\help-center\product\产品数据管理" `
  -KbName "learn-demo" -CollectionName "learn_demo" -SkipIfExists

# 评测
python scripts/eval_retrieval.py --tag baseline-A
python scripts/eval_retrieval.py --layer negative      # 只跑负样本层
```

评测集 `evals/cases.json` 分三层，共 30 条：`single-doc` 15 条（答案只落在一篇文档里）、
`cross-doc` 10 条（要两篇文档串联）、`negative` 5 条（语料里没有答案）。

注意事项（都是踩过的坑）：
- **脚本文件必须 UTF-8 with BOM**，否则 Windows PowerShell 5.1 按 ANSI 解析，中文导致语法错误
- **命令行参数用 ASCII**，中文经命令行传参会因控制台代码页被破坏（会建出乱码库名）
- 建库查找按 `collectionName` 而非名称，更稳定
- 上传必须带 `processMode=chunk`（缺了报"处理模式不能为空"）
- 改完 `application.yaml` 要重新 `mvn -pl bootstrap -am package`；只切单个开关时用
  `java -jar ... --rag.rerank.enabled=false` 覆盖，省一次打包

---

## 九、学习顺序建议

先读**一条完整链路**，再看**一个横切能力**，交替进行：

```
StreamChatPipeline（一条链路）
  → MultiChannelRetrievalEngine（检索编排）
    → FusionPostProcessor / RerankPostProcessor（融合与排序）
      → RoutingLLMService + ModelHealthStore（横切：路由与熔断）
        → FairDistributedRateLimiter（横切：限流）
          → IngestionEngine（另一条链路：入库）
```

每读完一个类，回答两个问题：**它解决什么故障？去掉会怎样？**
