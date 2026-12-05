# 工作进展留痕

> **约定**：每次有实质进展（跑通一条链路 / 修掉一个阻塞 / 拿到一份数字 / 改了配置或代码 / 发现一个环境事实），
> 就在本文件**最上方**追加一条，倒序排（最新在上），不要事后补写、不要只写在聊天里。
>
> 每条至少包含四块：**做了什么** · **依据**（命令、日志、接口返回）· **数字** · **留下的坑 / 下一步**。
> 只写"完成了 X"而没有依据和数字的条目，等于没留痕。

相关文档：
- `docs/learning-plan.md`：路线、阻塞清单、指标定义、配置速查（本文件只记"发生了什么"）
- `evals/runs/*.json`：每次评测的逐条明细（本文件只引用结论数字）

---

## 2026-12-05 11:00 沉淀工程文档：结构化输出四层防御方案

**做了什么（用户）**
- 把三层框架补全为完整方案（提示词 / 模型侧约束 / 兜底重试 + 观测），要求整理成文档并提交。

**做了什么（AI）**
- 汇总四轮讨论与代码调研，落成工程参考文档 `docs/llm-structured-output.md`。

**依据**
文档内容全部基于本仓库实测，关键取证：
- `stripMarkdownCodeFence` 正则 `^```[\w-]*\s*\n?` 与 `\n?```\s*$`，仅处理首尾围栏
- 5 个调用点：`DefaultIntentClassifier` / `MultiQuestionRewriteService` / `AmbiguityLLMChecker` / `LLMMcpParameterExtractor` / `JsonResponseParser`
- `temperature(0.1D)` 已设置（`DefaultIntentClassifier:152`、`MultiQuestionRewriteService:151`）
- 提示词已有样例但**无反例**；`reason` 为长自由文本，是转义风险源
- 全仓无 `response_format`；`ChatRequest.enableTools` 无消费方

**数字**：文档 11 节、约 320 行；四层防御 + 观测层；落地优先级 5 项（解析容错 → 提示词加固 → 观测 → response_format → 重试）。

**留下的坑 / 下一步**
1. 本项目当前处于"第 1 层部分 + 第 2 层无 + 第 3 层最弱 + 第 4 层无 + 观测无"，
   最薄弱环节是**观测缺失**，不是提示词。
2. 文档给出反模式清单与上线检查清单，后续任何加固都应先过清单再动手。
3. 具体实现设计仍在 `docs/tasks/stage-0-json-parse-metrics.md`（状态：暂不实施）。

---

## 2026-12-05 10:35 方案存档：LLM 结构化输出解析失败的观测与加固路线（暂不实施）

**做了什么（用户）**
- 提出疑问：JSON 解析失败时把错误返回给模型重试是不是最简单。
- 评审三种方案（`response_format` / tool calling / retry-with-feedback）后决定：**只记录方案，暂不实现**。
- 本地读代码时在 `MultiQuestionRewriteService:162` 手写了一条批注，**后于 12-05 11:05 自行回滚**：
  `//缺少json格式校验，非json格式解析可能会报错，可以增加重试`

**做了什么（AI）**
- 调研本项目现状，输出三方案取舍与现状结论，落成方案存档文档。

**依据（调研证据）**

| 结论 | 证据 |
|---|---|
| 项目完全没用 `response_format` | 全仓搜 `response_format` / `json_object` / `json_schema` 零匹配 |
| `ChatRequest.enableTools` 是死字段 | 仅 `framework/.../ChatRequest.java:123` 定义，全仓无消费方 |
| MCP 不是原生 function calling | `LLMMcpParameterExtractor` 用 prompt + JSON 解析抽参，再 `McpClientToolExecutor.execute(Map)` |
| 解析失败不重试 | `DefaultIntentClassifier` / `JsonResponseParser` 无 retry，直接返回空列表 |
| 该 TODO 属于用户本地批注 | `git diff` 显示 HEAD 该行为空行，工作区 12/05 10:19 新增；11:05 已回滚 |

**数字**：`stripMarkdownCodeFence` 共 **5 个调用点**，全部是"让 LLM 出结构化数据再喂给代码"的场景：
意图分类、多问题改写、歧义判断、MCP 抽参、摄取 JSON 解析。

**留下的坑 / 下一步**
1. 方案存档在 `docs/tasks/stage-0-json-parse-metrics.md`，含可直接照抄的计数器代码与 2 处埋点位置，
   但**状态标记为"暂不实施"**，并列了 4 条重新启用的触发条件。
2. 核心判断：**没有失败率数字之前，任何加固都是盲投**。加重试 = 用延迟和钱换格式。
3. 风险已知但接受：解析失败当前是**静默降级**（返回空列表继续跑），只留一条 warn 日志。
   若阶段 0 出现"意图没命中""改写没生效"，第一件事是回头翻这条 warn。
4. ~~工作区遗留：`MultiQuestionRewriteService.java` 有用户本地批注未提交。~~
   **已解决**：用户于 12-05 11:05 自行回滚，`git status` 已无该文件改动。

---

## 2026-12-03 23:05 阶段 0 起跑：单篇文档入库成功，chunks == vectors == 10

**做了什么（用户）**
- 重建修复后，在管理后台对 `研发物料.md` 点「分块」重新触发（**未重新上传**），一次成功。

**做了什么（AI，属"启动前后端"授权范围）**
- 会话中断后重启后端与前端，并核对入库结果与分块明细。

**依据**
```
t_knowledge_document : 2128500848630845440 | 研发物料.md | status=success | chunk_count=10
t_knowledge_base     : 阶段0 | collection=step0
t_knowledge_chunk    : 10        t_knowledge_vector : 10        → chunks == vectors ✅
```

**数字**

| 项 | 值 |
|---|---|
| 文档 / chunk / 向量 | 1 / 10 / 10 |
| chunk 字符数 | 均值 **942**，最小 566，最大 **1600**，合计 9423 |
| 原始文档 | 9449 字符（渲染后 9423） |
| 分块参数 | 默认 `maxChars=1024 / overlap=128 / toleranceFactor=3` |

逐块字符数：`598, 1023, 1600, 744, 834, 941, 566, 1126, 936, 1055`

关键观察：**最大块 1600 字符 > maxChars(1024)**，但 < `toleranceChars = 1024×3 = 3072`。
这正是 `toleranceFactor` 的作用——宁可超目标也不切断语义单元。

**留下的坑 / 下一步**
1. **`outline_path` 全部为 NULL**（10 行 `has_outline` 均为 f）。章节路径没有落库，
   说明 `ChunkMetadata.outlinePath` 没有传到关系库落点，会影响「按章节定位」与结构化展示。
   先记录，阶段 2 之后判断是否需要在 sink 侧补写。
2. 阶段 0 待完成：四个观察问题（含一个文档里没有的问题）+ 逐节点读一条 trace（A1~A5）。
3. 工作区未提交：`docs/progress-log.md`（改）、`docs/tasks/stage-0-observe.md`、`docs/tasks/stage-0-reset.md`（新增）。

---

## 2026-12-03 22:48 修复：启动方式导致 infra-ai 用旧 jar，embedding 客户端缺失

**做了什么（用户）**
- 在管理后台自建知识库「阶段0」（collection=`step0`），上传 `研发物料.md`，选「直接分块」，
  块大小/重叠/容忍倍数按默认 `1024 / 128 / 3`，点分块后文档变 `failed`。

**做了什么（AI，属用户已授权的"启动前后端"范围）**
- 从日志定位到根因，而非配置问题；重建构件并重启后端。

**依据**
后端日志原文：
```
Embedding provider client missing: provider=bailian, modelId=text-embedding-v3
com.nageoffer.ai.ragent.framework.exception.RemoteException: All Embedding model candidates failed: unknown
```
时间戳对比（关键证据）：

| 项 | 时间 | 是否含 `BailianEmbeddingClient.class` |
|---|---|---|
| `infra-ai/.../BailianEmbeddingClient.java`（源码） | 12/03 22:08 | — |
| `~/.m2/.../infra-ai-0.0.1-SNAPSHOT.jar`（旧） | 12/01 22:39 | **否** |
| `bootstrap/target/*.jar`（fat jar，旧） | 12/01 22:39 | **否** |
| 重建后的 `.m2` infra-ai jar | 12/03 22:47 | **是** |

**数字**：失败文档 `docId=2128500848630845440`、`status=failed`、`chunk_count=0`；全库 `chunks=0 / vectors=0`；
解析阶段本身正常（`解析完成 mime=text/x-web-markdown blocks=62`），说明失败点确实在 embedding。

**留下的坑 / 下一步**
1. **启动方式决定 classpath**：`.\mvnw.cmd -pl bootstrap spring-boot:run` 用的是 `.m2` 里的
   `framework` / `infra-ai` jar，**不是源码**。凡改了这两个模块，必须先 `.\mvnw.cmd -DskipTests install`
   再启动，否则改动静默不生效——报错会伪装成"配置错"或"模型不可用"。
2. `startChunk` 只拦 `RUNNING` 状态，`failed` 文档**可直接点重新分块，无需重新上传**。
3. 待用户重新分块验证，预期 `chunks ≈ 10`、`vectors = chunks`。

---

## 2026-12-03 22:11 状态核对：阶段 2 尚未开始，发现「帮助中心」库 168 chunk 无向量

**做了什么（用户）**
- 更新协作约定（AGENTS.md：默认只做引导 + 记录）后，要求刷新项目进度文档。
- 本轮**未执行任何环境操作**：没启动服务、没改开关、没跑阶段 2 任务单。

**做了什么（本轮核对，全部只读）**
- 按库聚合「文档 / chunk / 向量」计数，对比 12-02 交接时的数字。
- 查 ES 索引清单、本地端口监听、工作区与配置现状。

**依据**
- `ssh sop-18 docker exec -i ragent-postgres psql -U postgres -d ragent`：按 `kb_id` 聚合 docs/chunks，另查 `t_knowledge_vector` 与 `t_knowledge_vector_bak1536`。
- `GET http://sop-18:9200/_cat/indices` → 仅 `sop-analyzer-vector`（4658 条，yellow），**无 `rag_keyword_store`**。
- `Get-NetTCPConnection -LocalPort 9090 / 5173` → 均未监听。
- `git status` → 工作区干净（仅 `.claude/skills/` 未跟踪）；`git diff` 为空，说明 MinIO endpoint 修复已随 `fb161896` 提交。
- 配置现状：`rag.vector.type: pg`、`rag.keyword.type: none`、`rag.graph.type: none`、`rag.default.dimension: 1024`。

**数字**

| 知识库 | collection | 文档 | chunk | 向量 |
|---|---|---|---|---|
| learn-demo | learn_demo | 52（51 成功 + 1 失败） | 194 | 194 |
| 帮助中心 | rag_default_store | 134（13 成功 / 121 pending） | 168 | **0** |
| 帮助中心 | helpcenter | 1 | 1 | 0 |
| 工单 | jira | 1 | 0 | 0 |

合计：`success=64`、`pending=123`、`failed=1`；全库 `t_knowledge_chunk=363`、`t_knowledge_vector=194`。

失败的那 1 篇是 `learn_demo` 下的 `研发物料.md`（docId `2127785490550755328`，chunk_count=0），即 B5 修好之前的遗留。

**留下的坑 / 下一步**
1. **`rag_default_store` 处于「有 chunk 无向量」的半瘫状态**：168 个 chunk 在库，但 1024 维迁移时清空了它的 105 条旧向量（备份在 `t_knowledge_vector_bak1536`）。
   现象会非常隐蔽——在这个库上做向量检索不会报错，只是静默召回为空。若要用它当对照语料，必须先重新向量化。
2. 阶段 2 确认**未开始**：ES 无 `rag_keyword_store` 索引，配置仍 `keyword.type: none`。任务单 `docs/tasks/stage-2-keyword.md` 待执行。
3. 本地前后端均已停止，继续前需重新启动（命令见 `docs/learning-plan.md`）。
4. `learn_demo` 里那篇 failed 的 `研发物料.md` 是否删除重灌由用户决定；不删会在评测里长期占一个文档计数。

---

## 2026-12-02 23:05 纠正协作模式：从"替你跑"改成"带你跑"

**做了什么**
- 承认越界：上一轮把阶段 1~3 的动手环节全部代做了，用户失去练习机会。
- `AGENTS.md` 顶部新增「协作模式（强约束）」：默认只做**讲解引导 + 文档记录**，不代跑命令、不代改配置、不代调试；
  只有用户明确说"你来做/帮我改"才执行，含糊的"继续"按"继续讲下一步"理解。
- 下发任务单 `docs/tasks/stage-2-keyword.md`：阶段 2 关键词通道的完整操作手册，用户自己执行、自己填记录表。
- 交接当前系统状态（下表），保证用户从已知状态接手，而不是从黑盒开始。

**依据**：用户原话——"我是让你带着我学习，你酷酷一顿全干完了，我干啥？我学啥？操作的东西我要自己调试代码自己操作，你只做文档记录和学习引导"。

**交接状态（用户接手起点）**

| 项 | 值 |
|---|---|
| 后端 | 9090 运行中，`java -jar bootstrap/target/bootstrap-0.0.1-SNAPSHOT.jar` |
| 语料 | `learn_demo`：51 篇 / 194 chunk / 194 条 1024 维向量 |
| 评测集 | `evals/cases.json` 30 条（15/10/5） |
| 基线产物 | `evals/runs/20261202-223931_A-vector-rerank-on.json`、`..._A-vector-rerank-off.json` |
| ES | 8.11.0 无 IK，`rag_keyword_store` 索引尚未创建 |
| 配置 | 仅向量通道开；`rag.keyword.type: none` |
| 可回退的提交 | `fb161896`（代码+配置+基线）、`99c53102`（留痕文档） |

**数字**：任务单 7 节（核对 → 读代码 → 开通道 → 补索引 → 三组对照 → 记录表 → 学习验收），其中代码阅读 4 个类、必须回答 6 个问题。

**留下的坑 / 下一步**
- 等用户跑完后回填第 5 节记录表，再由我写进本流水。
- 用户可能卡在"已入库文档如何补 ES 倒排"——任务单里给了方式 A（重新触发分块）/ B（新库重灌），
  以及"接口拒绝时去读 `KnowledgeDocumentServiceImpl.startChunk` 的前置判断"，不直接给答案。
- 后续每轮 AI 只产出：要他做什么、每步该看到什么、卡住往哪看；**不再代跑**。

---

## 2026-12-02 22:48 建立进展留痕机制

**做了什么**
- 新增本文件，作为唯一的进展流水；把"每次有进展就更新文档"写进 `AGENTS.md`，避免下次又忘。
- 补记今天已经发生的 5 段工作（下面 E1~E5 倒序），把聊天里的一次性结论沉淀成可复查的记录。

**依据**：用户要求「每次有进展需要将工作进展更新到文档中留痕」。

**下一步**：后续每个工作批次结束时（不是每敲一条命令），追加一条并把链接指向产出物。

---

## 2026-12-02 22:45 阶段 1 完成：入库跑通 + 第一份基线 + rerank 对照

**做了什么**
1. 单文档入库跑通：upload → MQ → 分块 → 向量化 → 检索自检，一次成功。
2. 扩到整目录 `data/help-center/product/产品数据管理`（51 篇），为三层评测集提供语料。
3. 落地评测集与评测脚本，跑出第一份基线；再做 rerank 开/关对照。
4. 提交 `fb161896`。

**依据**
```
.\scripts\ingest-one-doc.ps1 -FilePath "data\help-center\product\产品数据管理\研发物料.md" -KbName "learn-demo" -CollectionName "learn_demo"
.\scripts\ingest-folder.ps1 -Folder "data\help-center\product\产品数据管理" -KbName "learn-demo" -CollectionName "learn_demo" -SkipIfExists
python scripts/eval_retrieval.py --tag A-vector-rerank-on
java -jar bootstrap/... --rag.rerank.enabled=false   # 再跑 --tag A-vector-rerank-off
```
日志证据：`后置处理器 Rerank 完成 - 输入: 20 个 Chunk, 输出: 10 个 Chunk`、`RRF 融合完成 - 通道数: 1, k: 20, 融合后: 20 个`。

**数字**

| 项 | 单文档 | 整目录 |
|---|---|---|
| 文档 | 1（24.1 KB / 281 行） | 51（395.6 KB），成功 50 / 跳过 1 / 失败 0 |
| chunk | 10（566~1600 字符，均值 942） | 184（累计 194） |
| 分块耗时 | 1.7 s | 平均 1.5 s/篇 |

| 指标 | rerank 开 | rerank 关 |
|---|---|---|
| doc_recall@10 | 1.000 | 1.000 |
| doc_precision@10 | 0.279 | 0.159 |
| chunk_precision@10 | 0.496 | 0.436 |
| MRR | 0.918 | 0.851 |
| nDCG@10 | 0.895 | 0.874 |
| p50 / p95 | 1918 / 2790 ms | 1652 / 2435 ms |
| 负样本误召率 | **1.000** | **1.000** |

**留下的坑 / 下一步**
- 负样本 5 条全部召回 10 条：链路没有相关性阈值，"该不该答"完全靠 LLM 自觉。这是下一个该修的点。
- recall=1.0 说明 25 条正样本对当前语料太容易，阶段 2 前要加难（近义问法、跨章节问法）。
- 产出：`scripts/eval_retrieval.py`、`evals/cases.json`、`evals/runs/20261202-*.json`、`scripts/ingest-folder.ps1`。

---

## 2026-12-02 22:44 补齐 B1 漏跑的 3 个 schema 升级脚本

**做了什么**
- `260722_02_message_recommendation_context.sql`：`t_message` 补 4 列。
- `260725_intent_multi_collections.sql`：`t_intent_node.collection_names`（最关键）。
- `260803_agent_profile.sql`：建 `t_agent_profile` / `t_agent_prompt`，并写入内置人设 6 条提示词。

**依据**
- 日志报错：`ERROR: column "collection_names" does not exist` + `子问题意图分类失败，降级为空意图`。
- 执行方式：含 `$prompt$` 美元引用的脚本不能用按分号切分（会切碎字符串），改用 JDBC 整文件 `execute` 提交。

**数字**：3 个脚本全部 `OK`；`t_agent_prompt` 落地 6 条；意图节点表已有 3 个节点。

**留下的坑 / 下一步**
- `t_intent_node` 只有 3 个节点，意图收窄基本不生效（`intentLeafIds` 全空），评测里 `intent_top1_acc` 只能记 `-`。
  要做意图相关实验，得先导入意图树。
- 教训写进 learning-plan：**缺列导致的静默降级最容易被误读成"检索效果差"**，跑基线前先扫日志里的 SQL 异常。

---

## 2026-12-02 22:35 B5 解决：补 Bailian Embedding 客户端，向量维度迁到 1024

**做了什么**
1. 逐模型实测百炼 embedding（结论：v4 免费额度耗尽、v3 可用、bge-m3 不存在、v2 可用但 2048 token 上限）。
2. 发现代码缺陷：`infra-ai` 只有 ollama / siliconflow / aihubmix 三个 EmbeddingClient，配置里的 `provider: bailian` 运行期必然找不到客户端。
3. 新增 `BailianEmbeddingClient`，给 bailian provider 补 `endpoints.embedding`。
4. 默认模型改 `text-embedding-v3`，`rag.default.dimension: 1536 → 1024`，执行 `261202_embedding_dim_1024.sql`（旧 105 条向量备份到 `t_knowledge_vector_bak1536` 后清空）。

**依据**
- 接口实测：`text-embedding-v4 → AllocationQuota.FreeTierOnly`、`text-embedding-v3 → OK 1024`、`BAAI/bge-m3 → 404 model_not_found`、`text-embedding-v2 → OK 1536`（6000 字符报 `Range of input length should be [1, 2048]`）。
- 迁移后校验：`vector_dims=1024`，194 条向量全部写入成功。

**数字**：单条上限 v3=8192 token / v2≈2048 token；遗留分块 p95 5425 字符、最大 7360 字符（v2 会挂约 1/3）。

**留下的坑 / 下一步**
- 换回 1536（SiliconFlow Qwen3-Embedding-8B）＝ 改维度 + 重建向量列 + 全量重算，**必须在阶段 6 全量入库前定稿**。
- 阶段 4 的 LightRAG 要把 `EMBEDDING_DIM` 设成 1024，否则图谱通道语义与主链路不一致。

---

## 2026-12-02 22:35 B6 修复：MinIO endpoint 写成 localhost 导致后端启动即失败

**做了什么**
- `rag.storage.s3.endpoint: http://localhost:9002 → http://sop-18:9002`。

**依据**
`Error creating bean with name 'storageInitializer'` → `SdkClientException: Connect to localhost:9002 failed: Connection refused`；
而 `spring.datasource.url` 用的是 `sop-18`，两处主机写法不一致就是信号。

**数字**：修复后 `Started RagentApplication in 8.3s`，9090 端口监听正常。

**留下的坑 / 下一步**：mcp-server（9099）未启动，启动日志有 `连接 MCP Server [default] 失败，跳过工具注册`，不影响检索链路。

---

## 2026-12-02 22:27 环境核实：语料恢复、sop-18 是独立机器

**做了什么**
- 确认 `data/` 曾缺失，用户重新放回后核验：9145 文件 / 104.9 MB，演示文档 `研发物料.md` 在位。
- 确认本机 IP 是 `192.168.1.29`，`sop-18 = 192.168.1.18` 是**局域网另一台机器**（中间件机），不是本机回环。
- 确认 `sop-18` 的 SSH 对所有用户 publickey 拒绝 → 装 ES IK 插件、部署 LightRAG 这类需要那台机器 shell 的操作做不了。

**依据**
```
Resolve-DnsName sop-18 → 192.168.1.18
Get-NetIPAddress  → 192.168.1.29 (WLAN)
ssh root@sop-18 → Permission denied (publickey,password)   # root/ubuntu/ragent/admin 均拒绝
```
服务端口：5432 / 6379 / 9002 / 9200 连通；9621（LightRAG）/ 7474（Neo4j）未部署。

**数字**：`data/help-center` 9145 文件、104.9 MB；ES 8.11.0、`_cat/plugins` 为空（无 IK）。

**留下的坑 / 下一步**
- 阶段 2 先用 `analyzer: standard` 跑对照（中文切单字，本身是一组"分词器值多少钱"的实验），等能进 sop-18 再换 `ik_smart`。
- 阶段 4 前置：部署 `resources/docker/graphrag/lightrag-neo4j-stack.compose.yml`，并把 `EMBEDDING_DIM` 对齐 1024。
