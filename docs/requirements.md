# Ragent AI 需求文档（功能清单 + 状态标注）

> 状态说明：✅ 已完成 | 🚧 进行中 | ⬜ 待实现
> 本文档只描述功能需求，不涉及设计与实现。状态依据源码与配置核实（2025-XX 基线）。

---

## 1. 用户端对话（C 端）

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 1.1 | 用户登录 / 登出（账号密码） | ✅ | `AuthController` + LoginPage，路由守卫 |
| 1.2 | 流式问答对话（SSE 打字机效果） | ✅ | `RAGChatController` → `StreamChatPipeline`，前端 `useStreamResponse` |
| 1.3 | 多轮会话管理（创建 / 列表 / 切换 / 删除） | ✅ | `ConversationController` + 会话侧边栏 |
| 1.4 | 回答附引用来源（来源文档 / 分块定位） | ✅ | `SourcesAssembler` + 前端来源展示 |
| 1.5 | 会话历史记忆（跨轮上下文） | ✅ | 摘要 + 近期历史合并 |
| 1.6 | 歧义问题澄清（追问引导） | ✅ | `IntentGuidanceService` 检测歧义后反问 |
| 1.7 | 示例问题推荐（引导用户提问） | ✅ | SampleQuestion，聊天空态展示 |
| 1.8 | 消息反馈（点赞 / 点踩） | ✅ | `MessageFeedbackController` |
| 1.9 | 文档在线预览（回答来源跳转查看） | ✅ | DocPreviewPage |
| 1.10 | 回答中断 / 停止生成 | ✅ | `StreamTaskManager` + 取消句柄 |
| 1.11 | 排队可视化（高并发时推送排队位次） | ✅ | 限流器 SSE 推送 |

## 2. 知识库管理（管理端）

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 2.1 | 知识库 CRUD（创建 / 编辑 / 删除 / 列表） | ✅ | KnowledgeListPage + `KnowledgeBaseController` |
| 2.2 | 知识库文档列表 / 状态查看 | ✅ | KnowledgeDocumentsPage |
| 2.3 | 文档分块（Chunk）查看 / 编辑 / 启停 | ✅ | KnowledgeChunksPage；文档分块处理中暂锁定编辑（产品约束） |
| 2.4 | 文档上传（浏览器文件，多格式） | ✅ | file 类型 + MultipartFile，含大小限制校验 |
| 2.5 | 文档 URL 拉取导入 | ✅ | url 类型，可带凭证 |
| 2.6 | URL 文档定时刷新（cron 调度） | ✅ | `KnowledgeDocumentScheduleJob`，含最小周期校验 |
| 2.7 | 飞书文档导入 | ✅ | feishu 类型 + `FeishuFetcher` |
| 2.8 | **服务器本地路径 / 目录导入** | ✅ | `LocalFileFetcher` + 目录展开 + 白名单；前端任务表单已支持「Local Path（服务器）」来源 |
| 2.9 | 对象存储托管源文件（S3/MinIO/RustFS/OSS） | ✅ | 私有桶 + 公读资产桶；OSS 需部署时配置密钥 |
| 2.10 | 知识图谱可视化 | ✅ | KnowledgeGraphPage + `GraphController`（LightRAG 后端，可选启用） |
| 2.11 | 图谱随向量写入自动同步 | ✅ | 可选开关（默认关闭以省成本），支持异步防抖重建 |
| 2.12 | Milvus 后端 Chunk 元数据增量更新 | ⬜ | 代码显式抛「待实现」，Milvus 部署形态下受限 |

## 3. 摄入流水线（离线构建）

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 3.1 | 可视化流水线定义（节点编排 / DAG） | ✅ | IngestionPage 流水线编辑器，`IngestionPipelineController` |
| 3.2 | 节点类型：获取 / 解析 / 分块 / 增强 / 富化 / 索引 | ✅ | 六类 `IngestionNode` SPI |
| 3.3 | 节点条件执行（结构化规则 / SpEL） | ✅ | `ConditionEvaluator`，支持 eq/ne/in/contains/regex/数值比较/exists |
| 3.4 | 解析器：Tika（PDF/DOCX/PPT/HTML） | ✅ | |
| 3.5 | 解析器：Markdown / CSV / Excel | ✅ | |
| 3.6 | 复杂 PDF / 图片 OCR（MinerU） | ✅ | |
| 3.7 | 分块策略：块感知 / 固定大小 / 结构感知 | ✅ | 标题/代码/表格/列表/图片感知 |
| 3.8 | LLM 增强（问答对生成等）与富化（元数据/摘要） | ✅ | Enhancer / Enricher，走模型路由 |
| 3.9 | 向量化与索引写入（pgvector / Milvus 双后端） | ✅ | 配置切换 |
| 3.10 | 跨存储同步：关键词索引（ES）、图谱（LightRAG） | ✅ | 装饰器旁路，可选启用 |
| 3.11 | 任务执行记录 / 节点级日志 / 状态跟踪 | ✅ | ingestion_task / ingestion_task_node，任务详情页 |
| 3.12 | 摄入任务来源：服务器本地目录（多文件批量） | ✅ | 前后端均已支持 |
| 3.13 | 摄入任务重试 / 断点续跑 | ⬜ | 单文件失败不中断但无重试机制 |

## 4. 检索系统（在线）

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 4.1 | 多通道并行检索：向量 | ✅ | pgvector / Milvus |
| 4.2 | 多通道并行检索：关键词（ES） | ✅ | 可选启用（默认 none） |
| 4.3 | 多通道并行检索：图谱（LightRAG） | ✅ | 可选启用 |
| 4.4 | 多通道并行检索：Web 搜索（YouCom） | ✅ | WebSearchChannel |
| 4.5 | 检索后处理：去重 → RRF 融合 → 重排 → 元数据富化 | ✅ | 四级 `SearchResultPostProcessor` 链 |
| 4.6 | 检索通道 SPI 扩展 | ✅ | 新通道实现接口即接入 |
| 4.7 | 空检索兜底回复 | ✅ | 短路返回 |
| 4.8 | 查询词映射（同义词 / 术语归一） | ✅ | QueryTermMapping，管理页可维护 |

## 5. 对话流水线（在线编排）

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 5.1 | 会话记忆加载（摘要 + 历史，并行） | ✅ | 失败各自降级 |
| 5.2 | 查询改写（指代消解 + 复杂问题拆分） | ✅ | `QueryRewriteService` |
| 5.3 | 意图识别（意图树多级分类） | ✅ | 见第 6 节 |
| 5.4 | 系统级意图直达（问候 / MCP 工具调用） | ✅ | 短路不走检索 |
| 5.5 | Prompt 组装（模板 + 检索上下文 + 记忆） | ✅ | `RAGPromptService` |
| 5.6 | 流式输出与引用来源回传 | ✅ | SSE |
| 5.7 | 回答后异步摘要（历史超阈值折叠） | ✅ | memory-summary 线程池 |
| 5.8 | RAG 全链路追踪（run/node 记录） | ✅ | RagTrace，管理端 Traces 页面查询 |

## 6. 意图识别

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 6.1 | 意图树管理（三级：领域/类目/主题） | ✅ | IntentTree/List/Edit 页面 + `IntentTreeController` |
| 6.2 | 意图节点配置（描述 / 示例问题 / 绑定知识库） | ✅ | |
| 6.3 | LLM 意图分类（带置信度打分） | ✅ | `DefaultIntentClassifier` |
| 6.4 | 置信度过滤 / TopK 筛选 | ✅ | `NodeScoreFilters` |
| 6.5 | 歧义检测与澄清追问 | ✅ | 多节点低置信触发 |
| 6.6 | 意图节点缓存 / 树缓存 | ✅ | `IntentNodeRegistry` + 缓存管理 |

## 7. 模型接入与治理

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 7.1 | 多供应商 Chat 接入（BaiLian / AIHubMix / SiliconFlow / Ollama） | ✅ | `ChatClient` SPI |
| 7.2 | Embedding 接入（多供应商路由） | ✅ | `RoutingEmbeddingService` |
| 7.3 | Rerank 接入（含空实现降级） | ✅ | BaiLian + Noop |
| 7.4 | VLM（视觉理解）接入 | ✅ | `RoutingVlmService` |
| 7.5 | 模型优先级路由（Tier 分级） | ✅ | `RoutingLLMService` |
| 7.6 | 模型健康状态 / 熔断（三态断路器） | ✅ | `ModelHealthStore` |
| 7.7 | 流式首包探测无感故障转移 | ✅ | `LlmFirstPacketProbe` + `ProbeStreamBridge` |
| 7.8 | Token 计数（预算控制） | ✅ | `TokenCounterService` |
| 7.9 | 模型健康 / 路由管理界面 | ⬜ | 仅配置文件维护，无管理页 |

## 8. 流量治理

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 8.1 | 分布式公平限流（FIFO 排队 + 原子出队） | ✅ | `FairDistributedRateLimiter` |
| 8.2 | 跨实例排队唤醒（Pub/Sub） | ✅ | RTopic |
| 8.3 | 租约自动过期防死锁 | ✅ | 可过期信号量 |
| 8.4 | 排队位次实时推送 | ✅ | SSE |
| 8.5 | 超时 / 取消公平出队 | ✅ | Ticket 状态机 |

## 9. MCP 工具服务

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 9.1 | 独立 MCP Server（9099 端口） | ✅ | mcp-server 模块 |
| 9.2 | 内置工具：天气 / 工单 / 销售 / YouCom 搜索 | ✅ | 四个 `McpToolExecutor` |
| 9.3 | 主应用侧 MCP 工具注册与调用（系统级意图直达） | ✅ | `rag/core/mcp` SPI |
| 9.4 | 新 MCP 工具热插拔扩展 | ✅ | 实现执行器接口即注册 |

## 10. 管理端通用

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 10.1 | 运营看板（Dashboard） | ✅ | 统计概览 |
| 10.2 | 用户管理（列表 / 启停） | ✅ | UserListPage |
| 10.3 | 系统设置（上传限制等） | ✅ | SystemSettingsPage + `RAGSettingsController` |
| 10.4 | 业务变更审计日志 | ✅ | BizChangeLogPage，操作留痕 |
| 10.5 | RAG 追踪查询 / 详情 | ✅ | Traces 列表 + 详情页 |
| 10.6 | 示例问题管理 | ✅ | SampleQuestionPage |
| 10.7 | 查询词映射管理 | ✅ | QueryTermMappingPage |
| 10.8 | 深色模式 / 主题 | ✅ | themeStore |
| 10.9 | 管理端 RBAC（角色权限细分） | ⬜ | 当前仅用户级，无角色权限体系 |

## 11. 非功能性

| # | 需求 | 状态 | 说明 |
|---|---|---|---|
| 11.1 | 分布式 ID（Snowflake） | ✅ | framework |
| 11.2 | 链路上下文透传（TTL 线程池包装） | ✅ | 10 个专用线程池全包装 |
| 11.3 | 幂等注解 / 统一响应封装 / 全局异常 | ✅ | framework |
| 11.4 | RocketMQ 消息生产封装 | ✅ | framework |
| 11.5 | Docker 一键部署编排（Milvus/RocketMQ/LightRAG/轻量版） | ✅ | resources/docker |
| 11.6 | 代码格式化门禁（Spotless） | ✅ | |
| 11.7 | 单元 / 集成测试覆盖 | 🚧 | 存在部分测试（如 ChunkPackerTest），覆盖面有限 |

---

## 待实现 / 进行中汇总（后续设计实现输入）

1. ✅ **服务器本地目录导入**：已完成（LocalFileFetcher + 目录展开 + allowed-roots 白名单 + 前端「Local Path（服务器）」表单入口）。
2. ⬜ **Milvus 后端 Chunk 元数据增量更新**（`updateChunksMetadata` 显式待实现）。
3. ⬜ **模型健康 / 路由可视化管理页**（当前仅 yaml 配置）。
4. ⬜ **摄入任务失败重试 / 断点续跑**。
5. ⬜ **管理端 RBAC 角色权限**。
6. 🚧 **测试覆盖补齐**。
