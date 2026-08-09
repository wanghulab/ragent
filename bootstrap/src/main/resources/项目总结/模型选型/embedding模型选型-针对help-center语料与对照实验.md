# Embedding 模型选型：结合 help-center 语料 + 多语种检索 + qwen/bge 对照实验

## 一、现有语料特征分析（基于 F:\Project Repository\ragent\data\help-center）

| 特征项 | 实际观察 |
| --- | --- |
| 文档规模 | 100+ 文档总字数 ≥ 14 万行，中等规模 |
| 内容分类 | 产品帮助文档：B2B 服务 / B2C 服务 / CRM / 平台；版本迭代公告：2021-2026 各年发版说明 |
| 文档结构 | 全部 Markdown，标准 H1/H2/H3 章节结构：`# 功能描述 / 业务规则 / 栏目说明 / 操作说明` 等 |
| 文本长度分布 | 单文档跨度大：短文档 100~500 字（如栏目说明），长文档 5000~20000 字（发版说明、发版全量说明） |
| 专业术语密度 | **非常高**：ERP / WMS / CRM / SKU / SN码 / 业财一体化 / O2O / 分润 / 拣货 / 批次 / 应收 等企业 SaaS 专有名词 |
| 语料语言 | 简体中文为主，夹杂少量英文术语（ERP、WMS、SEO、O2O、App、SOP 等），没有正式多语言内容 |
| 关键词匹配依赖 | **强依赖**：用户查询多为"订单免审策略怎么配"、"3C国补SN码在哪里报备"这类 **动词 + 专有名词组合**，专有名词命中率直接决定相关性 |

> **语料画像结论**：典型的 **"企业 SaaS 帮助中心 + 发版公告"** 场景，核心难点是 **专有名词精确匹配 + 长文档语义理解**，而非泛化语义相似度。

---

## 二、用户诉求拆解

### 2.1 核心诉求 1：繁体中文查询 → 命中简体中文文档

这是 **跨书写体系的跨语检索**，不是严格意义上的多语言（词汇语义相同，字形不同）。

| 方案 | 原理 | 优缺点 |
| --- | --- | --- |
| **A. 仅靠 embedding 模型跨繁体能力** | 模型在预训练中见过繁简对，隐式对齐向量空间 | 依赖模型本身，bge-m3 > qwen-emb-8b |
| **B. 查询侧繁→简归一化（推荐）** | 在 query rewrite 或 embedding 前加 OpenCC 繁简转换 | 成本低、确定性强，**与任何 embedding 兼容** |
| **C. 文档侧简→繁双写** | 入库时同时写简体向量和繁体向量，两路检索 | 成本高、一致性差，不推荐 |

**推荐组合：B + A 双保险**。即使 embedding 本身繁体能力一般，经过一层 OpenCC 转换也能稳定命中。这样 embedding 选型就不必被"繁体检索"这个诉求绑死。

### 2.2 核心诉求 2：qwen-emb-8b 与 bge-m3 作为对照组

两个模型需要同时存在于候选链里，但**不能共用同一个向量空间**：
- qwen-emb-8b 默认 1536 维
- bge-m3 默认 1024 维（或投影版 1536 维）

**关键原则：同一个 collection 的 schema 维度必须固定，不能混用。** 因此对照实验有两种工程落地方式（见第五节）。

---

## 三、embedding 维度选型

### 3.1 为什么项目目前默认 1536

`rag.default.dimension = 1536`（application.yaml:88），原因：
1. 与 qwen-emb-8b / text-embedding-3-large 原生维度对齐（都是 1536）
2. 这三个模型的 1536 维原生版都是精度最高的版本（没有做 Matryoshka / 线性投影降维）
3. 维度与现在的 Milvus / PGVector schema 绑定，无额外迁移成本

### 3.2 如果接 bge-m3，维度怎么选？

bge-m3 原生维度 1024，接入方案有两种：

| 方案 | 维度 | 说明 | 精度损失 |
| --- | --- | --- | --- |
| **方案一（推荐对照）**：双 collection 分治 | qwen 用 1536，bge 用 1024 | 两模型各自独立建库，查询时走两路再融合 | **无损失**，两个模型都用原生最优维度 |
| 方案二：单 collection 强制统一 1536 | 都设 1536 | SiliconFlow 等平台支持 bge-m3 输出 1536 维（线性投影层） | bge-m3 会有 1~3% 的精度损失，且需要向量库重建 schema |

### 3.3 最终建议的维度方案

| 向量库 collection | 维度 | 绑定模型 |
| --- | --- | --- |
| `rag_default_store`（现有） | **1536**（不变） | qwen-emb-8b / qwen-emb-local / text-embedding-3-large（现有链路） |
| 新增 `rag_default_store_bgem3`（对照专用） | **1024**（原生最优） | bge-m3 对照链路 |

> 两个 collection 用同一份语料分别入库，查询时同一 query 同时检索两路，再走 RRF 融合或单独打分对比，真正实现可控的 A/B 对照。

---

## 四、qwen-emb-8b vs bge-m3 针对本语料的适配性对比

结合 help-center 的 **"企业 SaaS + 专有名词多 + 长文档混合"** 画像，逐维度打分：

| 维度 | qwen-emb-8b（1536d） | bge-m3（1024d） | 适配结论 |
| --- | --- | --- | --- |
| 简体中文语义理解 | ⭐⭐⭐⭐⭐ 8B LLM 基座 SOTA | ⭐⭐⭐⭐ 标准中文榜 ~68 分 | qwen 胜 |
| 繁体→简体跨书检索（无转换） | ⭐⭐⭐ 一般 | ⭐⭐⭐⭐⭐ 多语种预训练充分，繁简对齐好 | bge-m3 胜；加 OpenCC 后两者打平 |
| 专有名词 / 术语精确匹配 | ⭐⭐⭐ 纯 dense，容易漂移 | ⭐⭐⭐⭐⭐ **Sparse + ColBERT 双保险**，关键词命中极强 | **bge-m3 显著占优**（本语料最关键的一条） |
| 长文档理解（≥4k 发版说明） | ⭐⭐⭐⭐⭐ Decoder-only + RoPE 长上下文稳定 | ⭐⭐⭐ BERT 架构 8k 注意力衰减明显 | **qwen 胜**（发版公告类文档受益大） |
| 短栏目 / FAQ 文档 | ⭐⭐⭐⭐ | ⭐⭐⭐⭐⭐ bge-m3 短文本基准更强 | bge 微胜 |
| 纯英文术语（"ERP/WMS/SEO/O2O"） | ⭐⭐⭐⭐ 中英对齐好 | ⭐⭐⭐⭐⭐ 100+ 语种预训练，中英术语映射稳 | bge 微胜 |
| 与 qwen Chat 协同（query rewrite 后 embedding） | ⭐⭐⭐⭐⭐ 同系列向量空间一致，改写后漂移小 | ⭐⭐⭐ 不同基座有漂移 | **qwen 胜** |
| 推理吞吐（批量入库 14 万行） | 300-500 条/s / A100 | 3000-5000 条/s / A100，**10x 快** | bge 胜 |
| API 成本 | 较低（硅基流动 8B embedding 便宜） | 更低（568M 价格约 8B 的 1/3-1/2） | bge 胜 |
| 离线本地部署门槛 | 8GB+ 显存（INT4） | 2GB 显存甚至 CPU 即跑 | bge 胜 |

### 4.1 适配结论（针对本 help-center 语料）

两者 **互补而非替代**，正好适合做对照组：

- **qwen-emb-8b 适合命中的典型 query**：长问句、复杂条件、跨章节推理（"B2C商城上线前需要配置哪些步骤，从域名到物流的顺序"）
- **bge-m3 适合命中的典型 query**：专有名词类、精确功能点查询（"3C国补SN码报备在哪"、"订单免审策略"）

因为 help-center 里两种 query 都大量存在，**对照实验的结果大概率是"混合融合 > 单模型"**。

---

## 五、对照实验落地的两种架构

### 5.1 方案 A：单 embedding 链 + 开关切换（简单，按模型全库重建）

最省资源，适合先快速看单模型效果。

```
┌───────────────────────────────────────────────┐
│      application.yaml ai.embedding            │
│                                               │
│  default-model: 【qwen-emb-8b / bge-m3 二选一】 │
│                                               │
│  candidates:                                  │
│   1. qwen-emb-8b   1536d    priority:1        │
│   2. bge-m3        1536d    priority:2        │  ← 注意维度统一为 1536
│   3. qwen-emb-local ...                       │
└───────────────────────────────────────────────┘
        ↓           切模型后
  重建 rag_default_store collection schema
        ↓
  重新入库全部文档
```

**优点**：改动小，路由层零改动。
**缺点**：每次切模型都要重建库 + 重入库，**无法做到同一 query 同时两路检索直接对比**。

### 5.2 方案 B（推荐）：双 collection 并行检索 + 结果融合

这才是"对照实验"的正确打开方式：同一份语料写两个独立向量空间，同一份 query 同时检索两路。

```
入库链路（写两遍，同一文档两个向量）：
  文档解析
     ├─→ qwen-emb-8b 1536d → rag_default_store collection
     └─→ bge-m3    1024d → rag_default_store_bgem3 collection

检索链路（读两路，RRF 融合排序）：
  用户 query（如繁体 "如何設定訂單免審策略"）
     │
     ├─→ 【可选】OpenCC 繁→简转成 "如何设定订单免审策略"
     │
     ├─→ qwen-emb-8b  向量化 → rag_default_store        → Top50
     └─→ bge-m3       向量化 → rag_default_store_bgem3  → Top50
                                   ↓
                         RRF / BordaCount 融合排序
                                   ↓
                              rerank 精排
                                   ↓
                              进 LLM 作答
```

**对照数据采集**：检索层埋点记录两路召回集的文档 id、分数、最终是否被 rerank 选中、最终是否出现在 LLM 引用段里，跑上 1~2 周就能拿到定量对比（MRR、Recall@k、引用率等）。

**优点**：真正的 A/B 对照，两路互不干扰，还能顺便验证融合是否优于单模型。
**缺点**：向量库存储翻倍、批量入库时间增加一倍（但 bge-m3 快 10 倍，净增加不大）。

---

## 六、最终推荐配置（方案 B 可直接落地）

### 6.1 application.yaml：embedding 候选同时上 qwen + bge

```yaml
ai:
  embedding:
    # 默认查询走 qwen 链路（和现有 rag_default_store 1536 对齐）
    default-model: qwen-emb-8b

    candidates:
      # ===== qwen 系（1536d，主链路，现有不变）=====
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

      # ===== 新增：bge-m3（1024d 原生最优，对照链路）=====
      - id: bge-m3
        provider: siliconflow
        model: BAAI/bge-m3
        dimension: 1024
        priority: 100   # priority 拉到最后，default 链路不会自动走到这里
```

> **关键点**：bge-m3 的 `priority: 100`，保证原来的 `default-chain` 不会走到 bge，避免误用维度不匹配的向量。对照实验由新增的"对照查询接口"显式调用 `embeddingService.embed(query, "bge-m3")`。

### 6.2 向量库：新增 bge 专用 collection

| collection | dimension | 绑定 embeddingModelId | 作用 |
| --- | --- | --- | --- |
| `rag_default_store`（现有） | 1536 | qwen-emb-8b | 主检索链路 |
| `rag_default_store_bgem3`（新增） | 1024 | bge-m3 | 对照链路 |

具体实现：在 KnowledgeBase 实体 / 向量库抽象层，增加一个"对照库绑定"字段，或为每个知识库建两套 schema（`*_qwen` / `*_bge`）。

### 6.3 繁→简查询归一化

在 `RAGChatService` 的 queryRewrite 之后、embedding 之前插一层 OpenCC：

```
用户输入（任意繁简混合）
    → query rewrite（扩展 / 拆分）
    → OpenCC 繁→简（如 "設定"→"设置"、"訂單"→"订单"）
    → qwen 与 bge 两路 embedding
```

**开源依赖推荐**：`com.github.houbb:opencc4j`（纯 Java，无 C++ 依赖，Spring Boot 友好）。

> 繁简转换放在查询侧即可，文档侧不需要重复转写，避免维护两份文本。

### 6.4 对照实验指标埋点（建议最少加这 4 个）

| 指标 | 说明 |
| --- | --- |
| `qwen_recall@20` | qwen 召回 Top20 中，被 rerank 选中的文档比例 |
| `bge_recall@20` | bge 召回 Top20 中，被 rerank 选中的比例 |
| `citation_qwen_ratio` | LLM 最终引用段落里，来自 qwen 单路独有 / bge 单路独有 / 两路共有 的比例 |
| `zh_ft_recall` | 繁体中文测试集（准备 50~100 条）的命中率，分 "加 OpenCC 前 / 后" 两组 |

跑满 2 周即可出定量结论，决定后续是 **qwen 单独用 / bge 单独用 / 融合用**。

---

## 七、一句话总结

1. **维度**：**继续沿用 1536 做主链路**（qwen 原生维度，零迁移），给 bge-m3 单独建 **1024d 对照 collection**，两个都用原生最优维度，不做投影降维。
2. **繁体检索**：**加一层 OpenCC 查询侧繁→简**，不依赖 embedding 本身的繁体能力，两个模型都能稳定对齐。
3. **对照实验**：推荐"**双 collection 并行入库 + 双路检索 RRF 融合 + 埋点对比**"，同一份语料/同一份 query 公平对比，同时还能验证混合是否优于单模型。
4. **针对 help-center 语料**：专有名词多 → bge sparse 有优势；长文档发版说明多 → qwen 长上下稳；两者做对照大概率出现 **融合 > qwen > bge** 的排序。