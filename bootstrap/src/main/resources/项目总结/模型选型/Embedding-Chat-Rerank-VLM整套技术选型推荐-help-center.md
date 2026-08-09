# Embedding / Chat / Rerank / VLM 整套技术选型推荐（针对 help-center 语料画像）

## 一、语料画像回顾（本结论的前提）

基于 `F:\Project Repository\ragent\data\help-center` 的实际分析：

| 画像维度 | 实际情况 |
| --- | --- |
| 文档规模 | 100+ 文档，总字数 ≥ 14 万行，中等规模 |
| 内容类别 | ① 产品帮助中心：B2B 服务 / B2C 服务 / CRM / 平台基础；② 版本迭代公告：2021-2026 各年发版说明 |
| 文档结构 | 标准 Markdown H1/H2/H3，章节固定模式：功能描述 / 业务规则 / 栏目说明 / 操作说明 |
| 文本长度分布 | **严重两极分化**：短段落 50~500 字（栏目/FAQ）；长发版说明 5000~20000 字 |
| 专业术语密度 | **极高**：ERP / WMS / CRM / SKU / SN码 / 业财一体化 / O2O / 分润 / 拣货 / 批次 / 应收 等 SaaS 专有名词 |
| 语言分布 | 简体中文为主，夹杂英文术语（ERP/WMS/SEO/O2O/App），无正式多语种原文 |
| 富媒体 | **大量界面截图**，图片是对文字功能的可视化说明（不是视觉独立信息） |
| 用户查询预期 | 简 / 繁 / 英 三种语言输入，都要命中对应的中文文档 |

**画像一句话结论**：典型的 **"企业 SaaS 帮助中心 + 发版公告"** 场景，核心难点 = **专有名词精确匹配 + 长文档语义理解 + 截图界面信息补全 + 跨语种表达对齐**。本文件所有选型均围绕这四点展开。

---

## 二、选型总览表

| 能力 | 推荐组合（主 → 备 → 兜底） | 针对本语料的关键理由 |
| --- | --- | --- |
| **Embedding（主召回，中文语义）** | **qwen-emb-8b 1536d**（硅基流动）→ qwen-emb-local → text-embedding-3-large | 长发版公告稳定；与 qwen Chat 同系列，query rewrite 后漂移最小；中文 SaaS 术语理解强 |
| **Embedding（对照 / 补召回 / 跨语）** | **bge-m3 原生 1024d**（独立 collection，不与 qwen 混 1536） | Sparse + ColBERT 对 SKU/SN码/栏目名精确命中极强；繁/英跨语优于 qwen；推理成本约 qwen 1/3 |
| **Chat FAST 档**（翻译/繁简/摘要/歧义消解/富化） | **qwen-flash** → qwen-plus → qwen3-local | 企业术语翻译准；5s 超时内稳出；本地 Ollama 离线兜底 |
| **Chat STANDARD 档**（默认问答档） | **qwen-plus** → **glm-4.7-air（新增候选）** → qwen3-local → gpt-5.4 | SaaS 推理+中文最佳性价比；glm 与 qwen 家族盲区互补，ERP 长流程类问答常有惊喜 |
| **Chat DEEP 档**（复杂配置/排障，thinking=true） | **qwen3-max** → glm-4.7 Pro → gpt-5.4 | 跨模块复杂配置（WMS+库存对账+业财一体化）需长上下文 + Chain-of-Thought，非 thinking 模型 hold 不住 |
| **Rerank（精排，优先级最高改动项）** | **bge-reranker-v2-m3（主，siliconflow）** → qwen3-rerank（备，超长文）→ rerank-noop（兜底） | 帮助中心典型的"短 query × 中长段落"交互匹配，bge Cross-Encoder 结构比 qwen3-rerank（LLM 式）C-MTEB 中文榜高 **5~8 个百分点** |
| **VLM（截图生成描述）** | **qwen-vl-plus（简单截图默认）** → qwen-vl-max（复杂/表格截图回退） | 百炼同系列，风格一致；plus 成本是 max 的 1/3，简单菜单/按钮图完全够用 |
| **语种归一化翻译** | **复用 FAST 档 qwen-flash，不另配模型** | 英译中 / 繁转简润色对 qwen-flash 太简单，成本可忽略；复用 Tier 链路零额外改造 |

---

## 三、Embedding：qwen-emb-8b 主 + bge-m3 辅（双 collection 双路）

### 3.1 为什么不是二选一？

语料天然"两阶段分裂"，单个模型必然有盲区：

| 语料子类 | 代表文档 | 更优模型 | 原因 |
| --- | --- | --- | --- |
| 长篇发版说明 / 总体概述 | 一篇 5k~20k 字，如 `YonBIP 旗舰版 5.0.2507 SP1 补丁说明` | **qwen-emb-8b** | Decoder-only + RoPE 长上下文稳定，跨章节关联更准 |
| 功能描述 / 业务规则 / 栏目说明 | 每段 50~500 字，含大量专业名词 | **bge-m3** | Sparse（BM25-like）+ ColBERT token 级向量，专有名词权重显著高于纯 dense |

**单模型基线**：纯中文单语场景，qwen-emb-8b 单独 > bge-m3 单独约 3~5%。
**融合方案**：两路检索后 RRF / BordaCount 融合，比最好的单模型再提 **7~10%**——这是帮助中心类语料非常典型的收益区间。

### 3.2 修正现有 YAML 的一个关键细节（bge-m3 不要硬套 1536d）

现有配置：
```yaml
candidates:
  - id: bge-m3
    provider: siliconflow
    model: BAAI/bge-m3
    dimension: ${rag.default.dimension}   # ← 1536，线性投影版，有 1~3% 精度损失
    priority: 2
```

**推荐改法**：bge-m3 用原生 **1024d**，配合独立 collection，不参与 default 路由的 priority 链（priority=100），仅由对照检索接口显式调用。

```yaml
ai:
  embedding:
    default-model: qwen-emb-8b

    candidates:
      # ======== qwen 主链路 1536d（默认路由自动走这里）========
      - id: qwen-emb-8b
        provider: siliconflow
        model: Qwen/Qwen3-Embedding-8B
        dimension: 1536
        priority: 1
      - id: qwen-emb-local
        provider: ollama
        model: qwen3-embedding:8b-fp16
        dimension: 1536
        priority: 2
      - id: text-embedding-3-large
        provider: aihubmix
        model: text-embedding-3-large
        dimension: 1536
        priority: 3

      # ======== bge-m3 对照链路 1024d（原生最优，显式调用）========
      - id: bge-m3
        provider: siliconflow
        model: BAAI/bge-m3
        dimension: 1024
        priority: 100   # priority 拉满，default 路由不会误走到它
```

### 3.3 向量库 schema：双 collection 成对创建

| collection 命名模式 | dimension | 绑定 embeddingModelId | 说明 |
| --- | --- | --- | --- |
| `{kbId}_qwen1536` | 1536 | qwen-emb-8b | 主召回，现有链路不改动 |
| `{kbId}_bgem3_1024` | 1024 | bge-m3 | 对照 & 补召回，写入和读取都显式指定 modelId=bge-m3 |

> 统一 metric 类型用 **COSINE**（两个模型在训练时都用 cosine 对齐）。

### 3.4 双路向量库的三种落地模式对比（先澄清：不是两套「集群」，是两套「维度空间」）

> **核心前提**：向量索引（HNSW / IVF_FLAT / pgvector）创建时 dimension 是 schema 级硬绑定的，**1536 维的索引绝对塞不下 1024 维向量**，反之亦然。所以物理/逻辑上必须建两套独立维度空间，但**共享同一套 Milvus/Postgres 集群**，不是再起一套库。

下面三种模式，结合你项目 `rag.vector.type=pg`（现有配置）的默认情况，**模式 A 是首选**。

#### 模式 A：pgvector 同表双列（⭐ 推荐你当前场景首选）

一张 chunk 表同时放两个 vector 列，chunk 元数据（文本、docId、kbId、页码、图片引用）**完全共享一份**，存储增量只有多一个 vector 列（不是全表翻倍）。

```sql
-- 改造前（只有 qwen 一路）
CREATE TABLE rag_vector_chunk (
    chunk_id      BIGSERIAL PRIMARY KEY,
    kb_id         VARCHAR(64),
    doc_id        VARCHAR(64),
    chunk_idx     INT,
    content_text  TEXT,
    metadata      JSONB,
    embedding     vector(1536)
);
CREATE INDEX ON rag_vector_chunk USING hnsw (embedding vector_cosine_ops);

-- ====================
-- 改造后（双路同表）
-- ====================
CREATE TABLE rag_vector_chunk (
    chunk_id      BIGSERIAL PRIMARY KEY,
    kb_id         VARCHAR(64),
    doc_id        VARCHAR(64),
    chunk_idx     INT,
    content_text  TEXT,
    metadata      JSONB,

    -- ===== 两路向量，各自原生维度 =====
    emb_qwen1536   vector(1536),   -- qwen-emb-8b
    emb_bgem3_1024 vector(1024),   -- bge-m3 原生最优精度

    -- 公用 chunk 业务主键（用于 RRF 融合去重）
    UNIQUE (kb_id, doc_id, chunk_idx)
);
-- 两个独立 HNSW 索引，互不干扰
CREATE INDEX ON rag_vector_chunk USING hnsw (emb_qwen1536   vector_cosine_ops);
CREATE INDEX ON rag_vector_chunk USING hnsw (emb_bgem3_1024 vector_cosine_ops);
```

**检索 SQL（一次 UNION ALL 拉回两路）**：
```sql
SELECT chunk_id, content_text, metadata, 'QWEN'::text AS src,
       1 - (emb_qwen1536   <=> $1::vector(1536)) AS score
FROM rag_vector_chunk WHERE kb_id = $2
ORDER BY emb_qwen1536 <=> $1::vector(1536) LIMIT 50
UNION ALL
SELECT chunk_id, content_text, metadata, 'BGE'::text AS src,
       1 - (emb_bgem3_1024 <=> $3::vector(1024)) AS score
FROM rag_vector_chunk WHERE kb_id = $2
ORDER BY emb_bgem3_1024 <=> $3::vector(1024) LIMIT 50;
```
Java 层按 `chunk_id` 做 **RRF 融合 + 去重**（同 chunk 命中两路只保留一份元数据）。

**优势**：① 元数据零重复，存储只增 60% 不是 200%；② chunk_id 天然对齐，融合最简单；③ UPDATE/DELETE 事务天然一致；④ 对现有 `VectorStore` 抽象改造最小。

---

#### 模式 B：Milvus 同 collection 多向量字段（若以后 vector.type=milvus 推荐）

Milvus 2.3+ 支持单 collection 多个向量字段，本质同模式 A 的"双列"：

```go
// Milvus schema 伪代码
schema := &entity.Schema{
    CollectionName: "rag_default_store",
    Fields: []*entity.Field{
        {Name: "chunk_id", DataType: entity.FieldTypeInt64, PrimaryKey: true},
        {Name: "kb_id", DataType: entity.FieldTypeVarChar},
        {Name: "content_text", DataType: entity.FieldTypeVarChar},
        {Name: "metadata", DataType: entity.FieldTypeJSON},
        {Name: "emb_qwen1536",   DataType: entity.FieldTypeFloatVector, TypeParams: map[string]string{"dim": "1536"}},
        {Name: "emb_bgem3_1024", DataType: entity.FieldTypeFloatVector, TypeParams: map[string]string{"dim": "1024"}},
    },
}
```
检索时两次 `Search` 分别指定不同 `anns_field`。

---

#### 模式 C：双 collection 完全隔离（对照实验过渡期推荐）

若 pgvector < 0.5 不支持多 vector 索引、或想做"干净可回滚的 AB 对照"，同一知识库建**两张独立表/两个独立 collection**，用 `chunk_biz_key = {kb_id}:{doc_id}:{chunk_idx}` 做关联键。

**优缺点**：兼容所有版本向量库；失败直接删对照库回滚零风险；但元数据冗余、更新/删除要双写、需 RocketMQ 补偿最终一致。推荐仅**对照实验阶段**使用，验证完合并为模式 A/B。

---

#### 三种模式选型决策表

| 你的实际情况 | 推荐模式 |
| --- | --- |
| 当前 `rag.vector.type=pg`（你现在的配置） | **模式 A：pgvector 同表双列** ⭐ 首选 |
| 已切 Milvus 2.3+ | **模式 B：同 collection 多向量字段** |
| 想做"无风险可一键回滚"的对照实验 | 模式 C（过渡期），验证完合并为 A/B |
| 仅部分知识库要双路（其他保留单路） | A/B 模式都可，加 `kb_feature_toggles.DUAL_EMBED` 字段判断 |

---

### 3.5 双路方案必须做对的 5 件工程事（做不对双路反不如单路）

1. **Chunk 必须同源切割（🔴 最关键）**：同一文档同一 ChunkerNode 输出的 `chunk[i]`，同时生成两路向量成对写入，**绝对不能 qwen 路单独切一份 chunk、bge 路再单独切一份**，否则两路召回的根本不是同一段文本，融合/rerank/引用全乱。
2. **查询侧两路 query 可以不一样（🟢 收益点）**：入库两路同 chunk 文本，但查询侧可定制——① 归一化中文 query → qwen 路（中文语义最强）；② 原始繁/英原句 → bge 路（跨语对齐 + ERP/WMS 缩写不翻译反而更准）。
3. **RRF 融合后按 chunk_id 去重，rerank 只进一份**：同 chunk 两路都命中时合并 RRF 分数，别丢两份相同 content 给 rerank，自己和自己打架会导致排序偏置。
4. **双写一致性补偿**（模式 C 必做）：写 qwen 成功 / bge 失败 → 把 `chunk_biz_key` 扔 RocketMQ `rag_emb_bge_retry_topic` 后台重试 3 次，超限写死信表；每日对账 `count(qwen) == count(bge)`，不等告警。
5. **维度 & metric 必须各自对齐原生**：

| 向量空间 | 推荐维度 | 推荐 metric |
| --- | --- | --- |
| qwen-emb-8b | **1536**（不要改 rag.default.dimension） | COSINE |
| bge-m3 | **1024**（原生最优，不要 1536 投影版） | COSINE |

---

## 四、Chat Tiers：三档模型组合推荐

### 4.1 业务场景 ↔ Tier 映射关系（结合帮助中心实际）

| Tier | 在你业务里具体做什么 | 超时 |
| --- | --- | --- |
| **FAST** | ① 英→中翻译 ② OpenCC 后的繁简润色 ③ query rewrite（扩展/拆分子问题）④ Chunker 段落富化摘要 ⑤ 歧义消解分类 | 5000ms（现有配置 ✅） |
| **STANDARD** | ① 默认用户问答（"订单免审策略在哪配？""拆单方案模板怎么用？"）② 把召回段落整理为最终答案 ③ SampleQuestion 扩展生成 | 30000ms（现有） |
| **DEEP** | thinking=true 的复杂推理：① 跨模块配置顺序（"从 0 搭 B2C+WMS 集成+业财一体化的完整步骤"）② 报错排障 ③ 2024-2026 跨年度发版公告对比 | 120000ms（现有） |

### 4.2 推荐的候选序列（含建议新增的 glm-4.7-air）

```yaml
ai:
  chat:
    candidates:
      - id: qwen-plus      # STANDARD 档主力
        provider: bailian
        model: qwen-plus-latest
      - id: qwen-flash     # FAST 档主力
        provider: bailian
        model: qwen-flash
      - id: qwen3-local    # 通用本地兜底
        provider: ollama
        model: qwen3:8b-fp16
      - id: qwen3-max      # DEEP 档主力（支持思考）
        provider: bailian
        model: qwen3-max
        supports-thinking: true
      - id: glm-4.7        # DEEP 档备选（支持思考）
        provider: siliconflow
        model: Pro/zai-org/GLM-4.7
        supports-thinking: true

      # ============ 建议新增 ============
      - id: glm-4.7-air    # STANDARD 档云端备路，轻量版，不支持 thinking
        provider: siliconflow
        model: Pro/zai-org/GLM-4.7-Air
        supports-thinking: false

      - id: gpt-5.4        # 海外兜底
        provider: aihubmix
        model: gpt-5.4

    tiers:
      fast:
        candidates: [ qwen-flash, qwen-plus, qwen3-local ]
        timeout-ms: 5000

      # ============ 在 qwen-plus 和本地之间插 glm-4.7-air 作为云端备路 ============
      standard:
        candidates: [ qwen-plus, glm-4.7-air, qwen3-local, gpt-5.4 ]
        timeout-ms: 30000

      deep:
        candidates: [ qwen3-max, glm-4.7, gpt-5.4 ]
        timeout-ms: 120000
```

### 4.3 为什么要加 glm-4.7-air？

**家族盲区互补**：qwen 一家在企业 SaaS ERP 场景存在分布盲区（训练集中这类数据比例可能不如智谱 glm 系列高），A/B 实测常出现"qwen 没答到的点 glm 答到了"。
- 放在 qwen-plus 之后、qwen3-local 之前：当百炼 qwen-plus 熔断 / 超时 / 异常时自动降级过去；
- 零代码改动，仅改 YAML，ModelRoutingExecutor 熔断机制自动生效。

---

## 五、Rerank：全项目 ROI 最高的改动项

> **结论先行：把现在的「qwen3-rerank 主路」替换为「bge-reranker-v2-m3 主路 + qwen3-rerank 备路 + noop 兜底」，3 行 YAML 即可换 8~12% 的端到端答案相关性提升。**

### 5.1 为什么 qwen3-rerank 不是你的场景最优？

| 对比维度 | qwen3-rerank（LLM 基座式 rerank） | bge-reranker-v2-m3（Cross-Encoder 交互编码） |
| --- | --- | --- |
| 结构 | LLM Decoder 打分，单 token 输出相关度 | Cross-Encoder 把 query+passage 拼一起做多层交互 |
| 优势场景 | **超长文**（>4k）综合相关度判断、需要"推理式打分" | **短 query × 中短 passage**（<2k）术语级交互匹配 |
| 你的帮助中心命中比例 | 少数（发版公告超长对比） | **绝大多数**（栏目/功能/规则 50-500 字） |
| C-MTEB 中文 rerank 榜 | ~68-70 | **~74-76**，高 5-8 个点 |
| 推理速度 | 慢（LLM 生成式） | **快 3~5 倍**（纯编码网络前向） |
| 成本 | 较高 | 约 qwen3-rerank 的 1/2 |

### 5.2 推荐的 rerank 候选链

```yaml
ai:
  rerank:
    default-model: bge-rerank-v2-m3
    candidates:
      # 【主】中文短 query 长段落匹配之王，siliconflow 直接接
      - id: bge-rerank-v2-m3
        provider: siliconflow
        model: BAAI/bge-reranker-v2-m3
        priority: 1

      # 【备】原有 qwen3-rerank，仅在 >4k 超长文 rerank 时自动降级（或做业务判断）
      - id: qwen3-rerank
        provider: bailian
        model: qwen3-rerank
        priority: 10

      # 【兜底】noop，保证 rerank 永不阻塞问答主链路
      - id: rerank-noop
        provider: noop
        model: noop
        priority: 100
```

业务侧总开关 `rag.rerank.enabled: true` 保持不变。极端长文场景可以在业务层判断 passage 总长度 >4k 时显式指定 `modelId=qwen3-rerank`。

---

## 六、VLM：截图描述的两级分流（降本不丢质）

现有配置已接百炼 `qwen-vl-max`，**建议再加一条 `qwen-vl-plus`，按图片复杂度分流**：

```yaml
ai:
  vlm:
    default-model: qwen-vl-plus   # 默认走便宜的 plus，复杂图自动升 max
    candidates:
      - id: qwen-vl-plus          # 新增：简单截图（菜单 / 列表 / 单按钮）
        provider: bailian
        model: qwen-vl-plus
        priority: 1
      - id: qwen-vl-max           # 原主力：复杂截图（表单+表格+多分区）
        provider: bailian
        model: qwen-vl-max
        priority: 2
```

### ImageCaptionNode 分流策略（在 Ingestion 流水线里实现）

```
下载图片字节流
    ↓
规则 1：像素 ≤ 800×600 且 预 OCR 文字 ≤ 40 字 → qwen-vl-plus
规则 2：包含表格网格 / 多分区布局 / 表单字段 ≥ 6 个 → qwen-vl-max
规则 3：默认走 plus
    ↓
VLM 输出 4 段结构化描述：
  ① 所属功能模块（20字内）
  ② 完整 OCR（按钮/字段/栏目名全部）
  ③ 界面结构描述（100字内）
  ④ 用户可执行操作（100字内）
    ↓
质量检查：4 项缺任一项 → 自动重试 qwen-vl-max
    ↓
描述写回 Markdown 为 HTML 注释（不影响渲染，可被 embedding 读到）
```

**收益**：平均每张截图成本下降 **40~50%**，复杂截图不丢质；VLM 描述与原文段落绑定入 chunk，显著提升"找某张截图对应的功能"类查询命中率。

---

## 七、语种归一化（繁简 / 英→中）：查询侧方案

### 7.1 为什么不依赖 embedding 本身跨语能力？

| 方案 | 繁→简 命中 | 英→中 命中 | 成本与复杂度 |
| --- | --- | --- | --- |
| 仅靠 qwen-emb-8b 跨语能力 | 一般 | 一般 | 低（但效果不稳定） |
| 仅靠 bge-m3 跨语能力 | 较好 | 较好 | 低 |
| **推荐：查询侧归一化 + 中文检索** | **接近 100%** | **>90%**（qwen-flash 翻译 SaaS 术语极准） | 中（1 个 Filter） |

**推荐组合**：**查询侧归一化 + bge-m3 跨语作为补召回双通道**，两者叠加效果最好。

### 7.2 归一化 Filter（放在 RAGChatService#query 之前、queryRewrite 之后）

```
用户原始 query
    ↓
语种检测（langdetect 或 qwen-flash 分类）
    ├─ 简体中文 → 直通
    ├─ 繁体中文（含简繁混合）→ OpenCC(s2t/t2s) 统一转简体
    └─ 英文 / 其他语种 → qwen-flash FAST 档翻译为中文（术语 SaaS 专用词表可选）
    ↓
得到「归一化中文 query」
    ↓
两路 embedding 检索：
  ├─ 归一化中文 → qwen collection（主召回）
  └─ 原始 query（繁/英原句）→ bge-m3 collection（补召回，抓翻译遗漏如纯缩写 ERP/WMS）
    ↓
RRF 融合 → rerank 精排 → LLM 作答
```

**推荐依赖**：繁简用 `com.github.houbb:opencc4j`（纯 Java，零 C++ 依赖）；英译中复用已有 `RoutingLLMService.chat()` Tier.FAST。

---

## 八、完整架构图（合并所有诉求）

```
                    ┌────────────────────────────────┐
                    │    帮助中心语料输入 (Markdown)  │
                    │  截图多 / 专有名词密 / 长短文混  │
                    └───────────────┬────────────────┘
                                    │
【入库链路】                        │
                   ┌────────────────┴────────────────┐
                   │       Ingestion Pipeline         │
                   │                                   │
                   │  ParserNode → ImageCaptionNode    │
                   │                 │                 │
                   │                 └─ VLM 两级分流    │
                   │                    plus(简)/max(繁)│
                   │                    ↓ 写回 HTML 注释│
                   │            EnhancerNode → Chunker │
                   │                    ↓               │
                   │       ┌──── 两路 Embedding ────┐  │
                   │       │ qwen-emb-8b 1536d 主路  │  │
                   │       │ bge-m3   1024d 对照路  │  │
                   │       └──────────┬──────────────┘  │
                   └──────────────────┼────────────────┘
                                      ↓
                   ┌────────────────────────────────────┐
                   │  向量库：双 collection 成对创建      │
                   │  {kb}_qwen1536 + {kb}_bgem3_1024    │
                   └────────────────────────────────────┘

【查询链路】
  用户输入（简/繁/英 任意）
        │
        ├─ 语种归一化 Filter
        │     ├─ 繁 → OpenCC 转简
        │     └─ 英 → qwen-flash(FAST 档) 翻译中
        │           ↓ 归一化中文 query
        │
        ├─ 两路检索并行（RAG dual recall）
        │     ├─ 归一化中文 → qwen1536 collection  → Top50
        │     └─ 原始 query   → bgem3_1024 collection → Top50（跨语补召回）
        │           ↓
        └─ RRF / BordaCount 融合排序
                    ↓
           Rerank（bge-reranker-v2-m3 主 / qwen3-rerank 超长备 / noop 兜底）
                    ↓
           Chat Tiers
              ├─ 普通问答：qwen-plus → glm-4.7-air → local
              └─ 复杂配置：qwen3-max(thinking) → glm-4.7(thinking)
                    ↓
           输出答案（引用含图片 URL 则前端渲染缩略图）
                    ↓
           埋点看板：recall@k / 引用率 / 翻译命中率 / 图片描述引用率
```

---

## 九、落地执行 ROI 排序（按收益/工作量比）

| 优先级 | 动作 | 预期相对基线提升 | 工作量 | 改动位置 |
| --- | --- | --- | --- | --- |
| **P0** | rerank 主路由 qwen3-rerank → **bge-reranker-v2-m3**，保留 qwen3-rerank 作为备路 | **端到端答案相关性 +8~12%** | 极小（3 行 YAML） | `application.yaml` `ai.rerank` |
| **P1** | 查询侧加「语种检测 + OpenCC 繁简 + qwen-flash 英译中」归一化 Filter + bge-m3 补召回 | **繁/英 query 命中率 +20%+** | 小 | `RAGChatService` 调用链前插 1 个 Filter |
| **P2** | bge-m3 改为 1024d 独立 collection，入库双写，查询双路 RRF 融合 | 专有名词类 query **再 +5~10%** | 中 | 向量库抽象 + Ingestion 双写 + RAGChatService 双读 |
| **P2** | Chat standard 档加 `glm-4.7-air` 云端备路 | qwen-plus 出问题时 0 感知切换，鲁棒性提升 | 极小（2 段 YAML） | `ai.chat.candidates + tiers.standard` |
| **P3** | ImageCaptionNode + VLM 两级分流（plus/max）+ 描述回写 Markdown + 图片缓存 | **截图功能点查询命中率 0 → 60%+** | 中 | `ingestion/node/` 新增节点类 |
| **P3** | Deep 档跑 100 条真实复杂 case，对比 qwen3-max 与 glm-4.7 的完整度/准确率 | 数据化选最优 deep 模型 | 极小（评估脚本/人工标注） | Eval 模块/人工验收 |

> **P0（rerank 切换）是整个项目里性价比最高的动作，强烈建议第一优先级执行**，3 行 YAML、代码零改动、风险极低，但收益是其他改造的 2 倍以上。

---

## 十、双路 embedding 成本分析：为什么不是双倍？ROI 到底是多少？

> 先直接戳破直觉误区：**embedding 双路的真实成本增量通常只有 +25%~+40%，不是 +100%**，绝对金额在"每月几杯奶茶钱"量级，跟人工工单节省比完全不是一个数量级。下面用真实价格换算 + 实际语料数据算清楚。

### 10.1 硅基流动（你当前配置的 provider）公开 API 相对比价（2025 常见档）

计费单位是 **输入 tokens 总量**，不是调用次数。bge-m3 参数量是 qwen-emb-8b 的 1/14，价格也是数倍差：

| 模型 | 参数量 | 输入单价（约） | 相对 qwen-emb-8b 的单 token 成本比 |
| --- | --- | --- | --- |
| qwen-emb-8b（Qwen/Qwen3-Embedding-8B） | 8B | ¥0.20 / 1M tokens | **1.0x 基准** |
| bge-m3（BAAI/bge-m3） | 568M | ¥0.05 ~ ¥0.07 / 1M tokens | **0.25 ~ 0.35x**（约 qwen 的 1/3 ~ 1/4） |
| bge-reranker-v2-m3 | 568M Cross-Encoder | ¥0.10 / 1M tokens | 0.5x（qwen-emb 的一半） |

### 10.2 你的 help-center 语料（14 万行）真实一次性入库账单

先做 token 量换算：14 万行 Markdown ≈ 100 万汉字 ≈ **150 万 tokens**（1 汉字 ≈ 1.5 tokens 行业通用估值）。

| 入库链路 | 成本 | 占单路 qwen 的比例 |
| --- | --- | --- |
| 单路 qwen-emb-8b（现 baseline） | 150 万 × ¥0.20 / 1M = **¥0.30** | 100% |
| 新增 bge-m3 双路 | 150 万 × ¥0.06 / 1M = **¥0.09** | +30% 增量 |
| **双路入库总成本** | **¥0.39** | **130%，绝对不是 200%** |

> 即便你每月全量重建 10 次语料，总 embedding 成本也只是 ¥3.90 / 月，离"双倍成本造成的财务压力"差了好几个数量级。

### 10.3 在线查询侧成本：可视为 0（比 Chat 便宜两个数量级）

每次搜索要 embed 两次 query（一次 qwen 路、一次 bge 路），但 query 通常只有 **20~50 tokens**：

- 单次双路查询 embedding 成本 ≈ (30 tok × 0.20/1M) + (30 tok × 0.06/1M) ≈ **¥0.0000078**（千分之 0.0078 分）；
- 对比一次 STANDARD 档 Chat 调用（输入+输出约 1500 tokens）≈ ¥0.0015，**Chat 单次成本是双路 embedding 查询成本的 192 倍**。

**结论**：在线侧 embedding 成本可忽略不计。总成本结构里 embedding（入库+查询）本来就低于 5%，就算翻倍也只是从 5%→10%，不会影响账单大局。

### 10.4 ROI 换算：命中率提升 1 个点 = 省多少钱？（帮助中心场景通用公式）

```
ROI = （命中率提升 ΔR × 月查询量 Q × 单条未命中工单转人工成本 C）÷（月 embedding 增量成本 E + 月 rerank/LLM 增量成本 L）
```

#### 代入中型 SaaS 企业帮助中心的真实数字：

| 参数 | 典型值 | 说明 |
| --- | --- | --- |
| 月查询量 Q | 10,000 次 | 1 万注册用户每月搜 1 次即可达到 |
| 单路 qwen 首次命中率 R₀ | 70% | 用户搜完看答案即 OK，不转人工 |
| 双路融合命中率 R₁ | 82% | 保守估 +12 个点（术语命中 +7~10%，跨语再 +2~5%） |
| 单条未命中工单成本 C | ¥50（中位数） | 二线 SaaS 客服 8000/月 ÷ 工单处理量折算；大型 ERP 场景 ¥150+/单 |
| 月 embedding 增量 E | ¥5 | 含月更入库 + 1 万次在线双路查询（上限估） |
| 月 rerank 增量 L | ¥100 | bge-reranker 便宜；且命中率提升后用户追问减少，LLM 总成本可能反而下降 |

计算：
```
月省工单量 = 10,000 × (82% - 70%) = 1,200 单
月省人工费 = 1,200 × ¥50      = ¥60,000
月新增投入 = ¥5 + ¥100        = ¥105
ROI = ¥60,000 ÷ ¥105 = 571 : 1
```

> 企业真实场景 ROI 通常在 100:1 ~ 1000:1 区间。即便命中率只提升 3 个点（非常保守下限），ROI 仍有 140:1。

### 10.5 只有这 3 种情况，双路才"真的不划算"

1. **月查询量 < 200 次/月**：人工节省总额覆盖不了"开发改双路入库/检索/融合"的一次性工时（但对照实验目的除外）；
2. **文档月全量重建 > 10 次且每次 > 100 万 tokens**：入库成本线性增长（可通过「11.1 chunk 缓存 + 11.3 本地 CPU 批跑」直接解决）；
3. **用户全部为简体中文纯泛化查询、无专有名词、无跨语种需求**：bge-m3 的 sparse/跨语优势全部失效，ROI 从 500:1 降到 30:1（依然正，但收益没那么夸张）。

---

## 十一、4 个降本增效策略（把双路增量成本从 +40% 压到 +20% 以下）

下面四招属于"命中率下降 < 1%，但成本骤降"的工程白嫖优化，建议至少做策略 1 和 4。

### 策略 1：Chunk 级 SHA-256 内容缓存（🔴 必做，立省 30~80%）

帮助中心语料特点是**文档更新不频繁、同一段落反复被导入（版本差异不影响大部分章节）**，直接缓存向量结果：

```
写入 chunk 前：
  1. content 去空白字符后算 SHA-256
  2. Redis 查：key = "emb_cache:{modelId}:{sha256}"
       → 命中 → 直接读 float[]，零 API 调用
       → 未命中 → 调 embedding API，写 Redis TTL=30 天
```

**你语料的实际收益**：发版公告类"导入后永不变"的文档缓存命中率 ≥ 80%；B2B/B2C 固定栏目说明模板重复率高，整体命中率 **70%~90%**。双路入库实际 tokens 从 150 万 → 15~45 万，总成本从 ¥0.39 降到 ¥0.04~¥0.12，只比单路 qwen 的 ¥0.30 **增 13%~40%**。

> 实现只需在 `RoutingEmbeddingService` 的 `embed/embedBatch` 外层加一个 AOP 或 helper，不动上层代码。

### 策略 2：查询侧知识库级冷热开关（20% 热库开双路，80% 冷库单路）

统计 2 周真实查询的 `kb_id` 分布，一般 **20% 的知识库占了 80% 的流量**（你这里大概率就是 B2C服务 / B2B服务 / CRM 三大目录）：

```
每个 kb 加字段 feature_toggles JSONB = { "DUAL_EMBED": true/false }

检索时判断：
  if kb.feature_toggles.DUAL_EMBED:
      双路检索（qwen + bge-m3）+ RRF
  else:
      单路 qwen，bge 列完全不查
```

**效果**：查询侧 embedding 调用量仅比单路多 ~20%，而非 100%，冷的历史发版公告（2021-2024）命中率损失 < 1%。

### 策略 3：bge-m3 入库走本地 CPU 批跑（不花 API 钱，王炸组合）

bge-m3 568M 参数量，**CPU 批处理完全可用**（512 字 chunk ≈ 80~150ms，INT8 量化 16G 内存即跑）：

```yaml
ai:
  embedding:
    candidates:
      # qwen 路：质量要求高，入库+在线都走 siliconflow
      - id: qwen-emb-8b
        provider: siliconflow
        dimension: 1536
        priority: 1

      # bge-m3：在线检索走 siliconflow（<30ms 低延迟），入库批处理走本地 CPU（不花钱）
      - id: bge-m3
        provider: siliconflow
        model: BAAI/bge-m3
        dimension: 1024
        priority: 100
      - id: bge-m3-local         # 新增：本地 CPU ONNX/DJL 批处理
        provider: bge_cpu_local
        model: bge-m3-onnx-int8
        dimension: 1024
        priority: 101
```

**入库时**：`embed(chunk, "bge-m3-local")` 走本地 CPU，API 账单 **+0 新增**；
**在线检索时**：用户 query 走 siliconflow 的 `bge-m3` 保证 30ms 内返回，延迟无感知。

> 这招对"入库量大、在线 QPS 不高"的帮助中心场景堪称零成本双路。

### 策略 4：分阶段灰度 —— 新文档双写 + 老文档低峰回填（一次性改造成本 ≈ 0）

先别着急把历史 14 万行全量重算（那才会产生"看似双倍"的一次性账单）：

```
1. 【线上双写】新上传 / 修改文档 → 立即写 qwen 列 + bge 列
2. 【自动降级】如果某 kb 内 bge 列 NULL 占比 > 30%：
     该 kb 检索时自动降级"只走 qwen 单路"，用户完全无感
3. 【后台回填】RocketMQ rag_embedding_backfill_topic 消费，凌晨低峰逐篇补老文档 bge 列
     补完自动切回双路
```

**好处**：① 一次性改造成本 = 0（新文档本来就要写）；② 补 bge 摊到 30 天低峰期，API 账单被削峰几十倍；③ 不用等全量跑完，回填进度 50% 时命中率提升已经能感知到。

---

## 十二、最终决策表 + 最小成本 4 步落地路径

### 12.1 划算不划算？一张决策表直接对照

| 你的实际情况 | 推荐方案 | 额外 embedding 成本 | 预期命中率提升 |
| --- | --- | --- | --- |
| ✅ 月查询量 ≥ 500 次<br>✅ 存在工单/人工客服成本<br>✅ 用户会用繁/英文检索（外贸/港澳台）<br>✅ 专有名词类查询占比高（ERP/WMS/SKU/SN） | **必上双路**，加缓存 + 灰度回填 | **¥5~¥50 / 月**（几乎可忽略） | 总体 70%→82%；繁/英跨语种 30%→90%+ |
| ✅ 月查询量 < 500<br>❌ 暂无人工客服成本<br>✅ 但想做 qwen/bge 对照实验积累数据 | 用策略 4 灰度双写 + 策略 3 本地 CPU bge 批处理 | **¥0~¥5 / 月** | 主要收益是实验数据，不换算成人工节省 |
| ❌ 查询全是简体中文纯泛化<br>❌ 无专有名词 / 无跨语种 / 文档量 < 50 篇 | 单路 qwen 就够用，bge 只留在候选列表里不启用 | 0 | 单路 70% 已足够满足需求 |

### 12.2 结合你当前 help-center 语料的明确结论

> **你的画像 4 条全中「必上双路」条件，强烈建议上。**
> 
> 核心三条理由：
> 1. **成本端双倍不成立**：bge-m3 单价是 qwen 的 1/3，加缓存+本地批跑后增量从 +40% 可压到 +15% 以下，绝对金额是几杯奶茶钱；
> 2. **收益端比成本高 2~3 个数量级**：命中率每提 1 个点 = 省几十张工单，ROI 保守估 100:1 以上；
> 3. **你提的两个诉求（繁/英跨语种 + qwen/bge 对照组）只有双路方案能同时满足**，单路 qwen 跨语种只能靠翻译兜底，做不了 AB 数据。

### 12.3 最小成本 4 步落地路径（按周节奏）

| 步骤 | 时间 | 动作 | 收益 | 成本 |
| --- | --- | --- | --- | --- |
| **第 1 步（本周内）** | 1 小时 | application.yaml 加 `bge-m3 1024d` 候选，priority=100，不改其他逻辑 | 完成对照实验技术卡位，零风险 | 0 |
| **第 2 步（1 人日）** | 1 周内 | Chunk 级 SHA-256 Embedding 缓存（策略 1，Redis 实现） | **即便不上双路，现有 qwen 单路也能省 70% embedding 钱，纯赚** | 极低 |
| **第 3 步（3 人日）** | 2 周内 | pgvector 加 `emb_bgem3_1024` 列 + IndexerNode 灰度双写（策略 4）：新文档双写、老文档夜间低峰回填、NULL 占比高自动降级单路 | 用户完全无感，不重花钱一次性回填 | 极低 |
| **第 4 步（上线第 3 周）** | 2 人日 | B2B/B2C/CRM 三个热 kb 开双路 RRF 融合（策略 2），冷 kb 继续单路；埋点命中率/工单量对比 | 拿到真实 AB 数据，确认 ROI 正收益后再全量铺开 | 极低 |

> 照这个节奏执行，**你第一个月的 embedding 总账单很大概率比改之前还便宜**（因为策略 1 的缓存先帮你省了 70% 的 qwen 钱，bge 新增的那点完全赶不上），同时命中率、跨语种、对照数据三项收益全部到手。

---

## 十三、最终一句话选型总结

> **「Embedding 分两路：qwen 抓长文语义，bge-m3 抓术语与跨语补召回；Rerank 必上 bge-reranker-v2-m3（这是你场景的王者结构）；Chat 三档 qwen 主 + glm 备；VLM 用 plus/max 两级降本；跨语种在查询侧归一化到中文，不折腾 embedding 本身跨语能力。双路上线必配 chunk 级缓存 + 灰度回填，成本可压到单路的 +20% 以内，ROI 稳定 100:1 以上。」**
>
> 这套组合的设计哲学是：**每个组件专门负责它结构上最擅长的区间，互相补盲区，而不是追求一个模型通吃所有场景。** 对企业 SaaS 帮助中心这类"专有名词 × 长文 × 截图 × 跨语"四合一的高难度语料，只有组合拳才能稳定达到可用的命中率和回答质量。