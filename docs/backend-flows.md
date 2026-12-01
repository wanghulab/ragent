# Ragent 后端核心流程图

> 基于源码梳理：`bootstrap/src/main/java/com/nageoffer/ai/ragent/`

## 1. RAG 向量库离线构建流程（摄入流水线）

入口：`IngestionTaskController` → `IngestionTaskServiceImpl` → `IngestionEngine.execute()`
流水线定义存于 DB（`ingestion_pipeline` / `ingestion_pipeline_node`），节点连线成 DAG，逐节点链式执行。

```mermaid
flowchart TD
    A[管理端创建摄入任务<br/>IngestionTaskController] --> B[IngestionTaskServiceImpl]
    B --> C[加载流水线定义 PipelineDefinition<br/>DB: ingestion_pipeline_node]
    C --> D[IngestionEngine.execute<br/>校验 DAG 无环 / 找起始节点]
    D --> E[FetcherNode 拉取文档]
    E -->|HTTP URL| E1[HttpUrlFetcher]
    E -->|飞书文档| E2[FeishuFetcher]
    E --> F[ParserNode 解析]
    F -->|PDF/DOCX/PPT/HTML| F1[Tika 解析器]
    F -->|Markdown| F2[CommonMark AST]
    F -->|CSV / Excel| F3[结构化解析器]
    F -->|复杂 PDF 图片| F4[MinerU]
    F --> G[ChunkerNode 分块]
    G -->|块感知| G1[标题/代码/表格/列表/图片]
    G -->|固定大小| G2[Fixed-size]
    G -->|结构感知| G3[Structure-aware]
    G --> H[EnhancerNode 增强<br/>LLM 生成补充信息]
    H --> I[EnricherNode 富化<br/>LLM 生成元数据/摘要]
    I --> J[IndexerNode 索引写入]
    J --> K[EmbeddingClient 向量化]
    K --> L{向量存储后端}
    L -->|rag.vector-store=pg| M[PostgreSQL + pgvector]
    L -->|milvus| N[Milvus]
    M --> O[GraphSyncingVectorStoreService<br/>同步写入 LightRAG 知识图谱]
    M --> P[KeywordSyncingVectorStoreService<br/>同步写入 ES 关键词索引]
    N --> O
    N --> P
    J --> Q[记录 NodeLog / 更新任务状态 COMPLETED]
```

要点：
- 每个节点是 SPI（`IngestionNode`），可配置、可条件执行（`ConditionEvaluator`）、独立记日志。
- 跨存储同步通过装饰器模式包裹向量写操作，主流程不感知。

## 2. 一个问题的询问到回答流程（流式对话流水线）

入口：SSE 接口 → `RAGChatServiceImpl` → `StreamChatPipeline.execute()`

```mermaid
flowchart TD
    A[用户提问 SSE 请求] --> B[RAGChatServiceImpl]
    B --> C[FairDistributedRateLimiter<br/>Redisson 分布式限流<br/>SSE 推送排队位次]
    C --> D[StreamChatPipeline.execute]
    D --> E[loadMemory<br/>ConversationMemoryService<br/>加载会话历史]
    E --> F[rewriteQuery<br/>QueryRewriteService<br/>指代消解 + 拆分子问题]
    F --> G[resolveIntents<br/>IntentResolver 意图树分类<br/>DefaultIntentClassifier LLM]
    G --> H{歧义检测<br/>IntentGuidanceService}
    H -->|需澄清| I[直接流式输出澄清话术<br/>短路返回]
    H -->|明确| J{全部系统级意图?}
    J -->|是 问候/MCP| K[streamSystemResponse<br/>执行 McpToolExecutor<br/>流式输出短路]
    J -->|否| L[RetrievalEngine 多通道并行检索]
    L --> M1[VectorSearchChannel<br/>pgvector/Milvus]
    L --> M2[KeywordSearchChannel<br/>ES]
    L --> M3[GraphSearchChannel<br/>LightRAG]
    L --> M4[WebSearchChannel<br/>YouCom]
    M1 & M2 & M3 & M4 --> N[检索后处理链]
    N --> N1[DeduplicationPostProcessor 去重]
    N1 --> N2[FusionPostProcessor RRF 融合]
    N2 --> N3[RerankPostProcessor 重排]
    N3 --> N4[MetadataEnrichmentPostProcessor 元数据富化]
    N4 --> O{检索结果为空?}
    O -->|是| P[兜底回复短路]
    O -->|否| Q[Prompt 组装<br/>RAGPromptService + 模板]
    Q --> R[RoutingLLMService 选模型<br/>Tier 优先级 + ModelHealthStore 熔断]
    R --> S[LlmFirstPacketProbe 首包探测<br/>失败经 ProbeStreamBridge 无感切换]
    S --> T[流式 LLM 输出<br/>StreamCallback 到 SseEmitterSender]
    T --> U[SourcesAssembler 附引用来源]
    U --> V[消息/摘要持久化 + RagTrace 链路记录]
```

要点：
- 三个短路点：歧义引导、系统级意图（问候/MCP 工具）、空检索兜底。
- 流式链路的模型故障转移对客户端透明：首包超时自动切换候选模型重发。

## 3. 建议继续补充的流程

| 流程 | 核心类 | 
|---|---|
| 模型路由与熔断 | `RoutingLLMService`, `ModelHealthStore`, `ModelSelector` |
| 分布式限流 | `FairDistributedRateLimiter`（Lua 出队 + 信号量 + Pub/Sub）|
| 意图树构建 | `IntentTreeFactory`, `IntentNodeRegistry` |
| 会话记忆/摘要 | `ConversationMemoryService`, memory-summary 线程池 |
