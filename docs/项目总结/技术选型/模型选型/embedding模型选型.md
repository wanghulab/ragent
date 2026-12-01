# Embedding 模型选型：qwen-emb-8b vs bge-m3

## 一、基础参数对照

| 维度 | qwen-emb-8b（Qwen3-Embedding-8B） | bge-m3（BAAI/bge-m3） |
| --- | --- | --- |
| 厂商 | 阿里云通义千问团队 | 智源研究院 BAAI |
| 发布时间 | 2025 年（Qwen3 系列同期） | 2024 年初 |
| 参数量 | 8B | ~568M（base 版） |
| 基础架构 | Qwen3 Decoder-only（LLM + embedding 头） | BERT-style Encoder（XLMRoberta 系） |
| 最大输入长度 | 8192 tokens | 8192 tokens |
| 默认输出维度 | 1536 | 1024 |
| 多语言支持 | 中英为主 + 多语种通用 | 100+ 种（中 / 英 / 日 / 韩 / 法 / 德 / 俄 / 西 …） |
| 表示类型 | 仅 Dense 向量 | **Dense + Sparse (BM25-like) + ColBERT token-level 多向量** |
| 开源许可证 | Apache 2.0（可商用） | MIT（可商用） |

---

## 二、质量表现（MTEB / C-MTEB 榜）

| 指标 | qwen-emb-8b | bge-m3 | 结论 |
| --- | --- | --- | --- |
| **C-MTEB 中文总榜** | **≈ 70-72** | ≈ 66-68 | qwen-emb-8b **中文领先 3~5 个点**，处在中文 SOTA 梯队 |
| MTEB 英文总榜 | ≈ 68-70 | ≈ 65-67 | qwen-emb-8b 略胜 |
| 长文本检索（≥ 4k） | 强（Decoder-only + RoPE 长上下文稳定） | 中（BERT 8k 时注意力衰减明显） | **qwen-emb-8b 长文本更稳** |
| 代码 / 结构化检索 | 强（基座本身代码能力强） | 一般 | qwen-emb-8b 胜 |
| 小样本 / 低资源语种 | 一般 | **强**（多语言预训练更充分） | bge-m3 小语种场景显著更稳 |

> 小结：中文知识库为主 → **qwen-emb-8b 质量占优**。

---

## 三、推理成本与部署难度

| 维度 | qwen-emb-8b | bge-m3 |
| --- | --- | --- |
| **FP16 显存占用** | **≥ 18GB**（A10 / 3090 Ti 起步） | **≤ 2GB**（消费级卡甚至 CPU 即可跑） |
| **INT4 量化后显存** | ~5-6GB（3060 12G / 4060Ti 可跑） | ~600MB |
| 单条推理延迟（GPU） | ~25-50ms / 条（A10） | **~2-5ms / 条**，快 10 倍 |
| 批量吞吐（bs=64） | ~300-500 条/s（A100） | **3000-5000 条/s**，快 10 倍 |
| CPU 可用性 | 几乎不可用（单条 3-5s） | 可用（单条 ~50ms） |
| Ollama 一键部署 | ✅ 项目中已配置 `qwen-emb-local` | ❌ 官方镜像不热门，需自行打包 |
| 云端 API 可用度 | ✅ 硅基流动 / 百炼均有，价格低（项目现用 siliconflow） | ✅ SiliconFlow 等也提供 |

> 小结：bge-m3 的资源门槛是 qwen-emb-8b 的 1/10，吞吐是 10 倍+，**成本碾压**。

---

## 四、特殊能力差异

### 4.1 bge-m3 独有：多向量混合检索

bge-m3 一次推理同时输出三种表示：

| 表示类型 | 作用 | 适用场景 |
| --- | --- | --- |
| Dense 向量（1024d） | 语义相似度匹配 | 泛化理解、同义改写 |
| Sparse 向量（高维，BM25-like） | 关键词精确命中 | 专有名词 / 型号 / 缩写 / 数字 |
| ColBERT token-level 向量 | 细粒度 token 级交互 | 句子级段落级高精度排序 |

配合 Milvus / Elasticsearch 的 **Hybrid Search**，对"专有名词 / SKU / 订单号 / 人名"类查询显著优于纯 Dense 的 qwen-emb-8b。

### 4.2 qwen-emb-8b 独有：深度语义理解

8B LLM 基座带来的优势：
- 复杂多跳 query（"A 中关于 B 且排除 C 的章节"）理解更准
- 代码文档、数学公式、结构化表格转文本更鲁棒
- 与同系列 Chat 模型（qwen-plus / qwen3-max）**向量空间协同更好**，query 改写后 embedding 漂移更小

---

## 五、结合本项目配置的选型建议

当前项目 embedding 链路（application.yaml `ai.embedding`）：

```
default-model: qwen-emb-8b

candidates:
  1. qwen-emb-8b     provider: siliconflow   priority: 1   （云端 API，中文质量保证）
  2. qwen-emb-local  provider: ollama        priority: 2   （本地 Ollama 8B，断网兜底）
  3. text-embedding-3-large  provider: aihubmix  priority: 3  （第三方海外模型兜底）
```

### 5.1 当前配置是否合理？

**对本项目（中文 RAG 为主、多环境部署兜底）来说，当前选择是合理的：**
- 走云端 qwen-emb-8b API → 保证中文检索质量（8B SOTA 梯队）
- 本地 Ollama qwen-emb → 离线 / 内网 / 断网兜底
- 海外 text-embedding-3-large → 第三路保险

### 5.2 什么情况下值得把 bge-m3 加为候选？

| 场景 | 是否建议加入 bge-m3 |
| --- | --- |
| 知识库 80% 是中文短文档 / FAQ | 不建议（qwen-emb-8b 已够用） |
| 知识库长文档多（合同 / 报告 ≥ 4k 字） | 不建议（qwen-emb-8b 长文本更强） |
| **本地部署机器只有 ≤ 8G 显存 / CPU 部署** | **强烈建议**：用 bge-m3 替换 `qwen-emb-local` 作为本地默认 |
| 用户查询偏关键词（型号 / SKU / 订单号 / 专有名词） | 建议：引入 bge-m3 并开启 Milvus Hybrid Search（dense + sparse） |
| 多语言知识库（东南亚 / 欧洲多语种） | 建议：bge-m3 多语言预训练更充分 |
| 百万级文档大规模批量入库、GPU 预算有限 | 建议：bge-m3 10x 吞吐，省时间和 API 费用 |

### 5.3 兼容提醒：维度对齐

本项目向量库默认维度 `rag.default.dimension = 1536`，与 qwen-emb-8b 对齐。
如果切换到 bge-m3（默认 1024 维），需要二选一：
1. **改维度**：向量库重建为 1024 维，同时修改 `application.yaml` 中 dimension 字段；
2. **保持 1536**：部分平台（如 siliconflow）支持 bge-m3 指定输出 1536 维（线性投影版），可直接兼容但精度略有损失。

---

## 六、一句话总结

| 场景 | 推荐模型 |
| --- | --- |
| 中文为主、追求检索质量、有 API 预算 / 大显卡（≥ 12G） | **qwen-emb-8b**（项目当前选择 ✓） |
| 本地化部署、资源有限（≤ 8G 显存 / CPU）、要低成本高吞吐、偏关键词或多语种检索 | **bge-m3** |

### A/B 测试落地方式（不动现有链路）

在 `application.yaml` 的 `ai.embedding.candidates` 追加一条，通过 `priority` 控制是否启用：

```yaml
- id: bge-m3
  provider: siliconflow     # 或自建 noop/provider
  model: BAAI/bge-m3
  dimension: 1024           # 或 1536（需向量库 schema 对应调整）
  priority: 0               # 设 0 置顶，设 1.5 插在 qwen-emb-8b 之后
```

切流只改 priority 即可，路由层零改动。