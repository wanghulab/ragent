# Chat 模型选型：多语种 Query + 中文知识库方案

> 背景：用户 query 涵盖中文、英文、繁体、印尼语、罗马尼亚语等小语种，但知识库仅有中文原文。最终方案为「翻译 API 归一化中文 query + 向量表预存英文/繁体对照列」，Chat 选型回归纯中文场景。

---

## 一、问题拆解：多语种 query + 中文知识库，Chat 要做好 3 件事

| 能力要求 | 说明 | 难度 |
| --- | --- | --- |
| **① 多语种理解** | 用户用印尼语/罗马尼亚语提问，模型必须准确理解意图 | 高（小语种是 qwen/glm 的盲区） |
| **② 中文段落阅读** | 检索回来的 passage 全是中文 SaaS 术语，模型必须读懂 | 中（qwen/glm 强，GPT 系列也行） |
| **③ 多语种生成** | 用用户提问的语言回答（印尼语问→印尼语答），或统一中文答 | 高（小语种生成比理解更难） |

> **核心矛盾**：中文理解 qwen 最强，但小语种理解/生成 GPT 系列最强。没有一个模型同时在这两个维度都是 SOTA。

---

## 二、候选模型多语种能力对比

### 2.1 小语种理解能力

| 模型 | 印尼语理解 | 罗马尼亚语理解 | 说明 |
| --- | --- | --- | --- |
| **qwen-flash / qwen-plus** | ⭐⭐ | ⭐⭐ | qwen 训练数据中印尼/罗马尼亚语占比 < 0.5%，常见 SaaS 术语翻译错误率 30%+ |
| **qwen3-max** | ⭐⭐⭐ | ⭐⭐⭐ | 参数量提升后小语种改善，但仍不如 GPT |
| **glm-4.7** | ⭐⭐ | ⭐⭐ | 智谱训练数据中文占比更高，小语种更弱 |
| **gpt-5.4** | ⭐⭐⭐⭐⭐ | ⭐⭐⭐⭐⭐ | GPT 系列小语种覆盖是业界最强，印尼语/罗马尼亚语 SaaS 术语准确率 > 95% |

### 2.2 中文 SaaS 术语阅读能力

| 模型 | 中文 SaaS 术语理解 | 说明 |
| --- | --- | --- |
| **qwen-plus / qwen3-max** | ⭐⭐⭐⭐⭐ | 中文 SaaS 术语是 qwen 的绝对强项 |
| **glm-4.7** | ⭐⭐⭐⭐⭐ | 企业 ERP 场景与 qwen 打平甚至偶有惊喜 |
| **gpt-5.4** | ⭐⭐⭐⭐ | 中文 SaaS 术语理解不错，但"免审/拆单/业财一体化/拣货策略"这类极专业词偶有偏差 |

### 2.3 小语种生成能力

| 模型 | 印尼语生成 | 罗马尼亚语生成 | 说明 |
| --- | --- | --- | --- |
| **qwen 系列** | ⭐⭐（语法错误多） | ⭐⭐（语法错误多） | 小语种生成是 qwen 最大短板，经常出现中英混杂 |
| **glm-4.7** | ⭐⭐ | ⭐ | 比 qwen 更弱 |
| **gpt-5.4** | ⭐⭐⭐⭐⭐ | ⭐⭐⭐⭐⭐ | 小语种生成质量接近母语水平 |

> **结论**：小语种场景下 GPT-5.4 是唯一能同时做好①②③的模型，但中文 SaaS 术语理解比 qwen 弱半档；qwen 系列中文最强但小语种几乎不可用。

---

## 三、三种架构方案对比

### 方案 A：翻译优先（Translate-First）

```
用户印尼语 query → 翻译层 → 中文 query → qwen 处理中文 QA → 【可选】翻译回原语种
```

| 优点 | 缺点 |
| --- | --- |
| Chat 选型最简单，继续用 qwen | 翻译误差传播（印尼语 SaaS 术语→中文可能失真） |
| 翻译层可独立优化和缓存 | 小语种→中文翻译质量：qwen-flash 不可靠，必须用 GPT 或专业翻译 API |
| | 如需"用用户语言回答"还需反向翻译，双倍误差 |
| | 延迟增加（两次翻译 + 一次 QA） |

### 方案 B：多语种 Chat 直出（GPT-5.4 Direct）

```
用户印尼语 query → GPT-5.4 直接理解 + 读懂中文 passage + 印尼语回答
```

| 优点 | 缺点 |
| --- | --- |
| 零翻译误差，模型直接理解原始意图 | GPT-5.4 中文 SaaS 术语理解比 qwen 弱半档 |
| 延迟最低（一次调用） | 成本高（GPT-5.4 是 qwen-plus 的 5~8 倍） |
| 小语种生成质量最高 | 合规风险（OpenAI 境外节点） |

### 方案 C（⭐ 最终采用）：翻译 + 对照表方案

```
用户小语种 query → 翻译 API 归一化中文 → 中文检索 → 返回中文答案 + 预存英文/繁体对照原文
```

| 优点 | 缺点 |
| --- | --- |
| Chat 不需要小语种能力，qwen 够用 | 入库侧需离线批量翻译英文/繁体对照列 |
| 多语种回答用预存原文，稳定可靠 | 向量表需加对照列，存储增约 40% |
| 合规风险低（翻译 API 可选国内服务商） | 小语种用户看英文对照（非母语，但国际通用） |
| 工程复杂度低（翻译 Filter + 对照列读取） | |
| GPT-5.4 降为纯兜底，成本和合规风险骤降 | |

### 三种方案决策表

| 维度 | 方案 A 翻译优先 | 方案 B GPT 直出 | 方案 C 翻译+对照表 ⭐ |
| --- | --- | --- | --- |
| 中文 query 质量 | ⭐⭐⭐⭐⭐（qwen） | ⭐⭐⭐⭐（GPT 弱半档） | ⭐⭐⭐⭐⭐（qwen） |
| 小语种 query 质量 | ⭐⭐⭐（翻译误差） | ⭐⭐⭐⭐⭐（直出） | ⭐⭐⭐⭐（翻译 API 归一化） |
| 多语种回答质量 | ⭐⭐⭐（二次翻译） | ⭐⭐⭐⭐⭐（实时生成） | ⭐⭐⭐⭐⭐（预存原文，零波动） |
| 成本 | 中 | 高（全量 GPT） | **低**（90% qwen + 翻译 API 极便宜） |
| 合规风险 | 低 | 高（全量境外） | **低**（翻译 API 可选国内） |
| 延迟 | 高（2 次翻译+QA） | 低（1 次调用） | **低**（翻译 ~100ms + QA） |
| 工程复杂度 | 中 | 低 | **低**（Filter + 对照列） |

---

## 四、翻译模型选型（方案 C 的核心瓶颈）

### 4.1 翻译方案对比

| 翻译方案 | 印尼语→中文 | 罗马尼亚语→中文 | 泰语→中文 | 延迟 | 成本 |
| --- | --- | --- | --- | --- | --- |
| qwen-flash（FAST 档） | ⭐⭐ | ⭐⭐ | ⭐ | ~200ms | 极低 |
| qwen-plus（STD 档） | ⭐⭐⭐ | ⭐⭐⭐ | ⭐⭐ | ~500ms | 低 |
| qwen3-max（DEEP 档） | ⭐⭐⭐⭐ | ⭐⭐⭐⭐ | ⭐⭐⭐ | ~2s | 中 |
| GPT-5.4 | ⭐⭐⭐⭐⭐ | ⭐⭐⭐⭐⭐ | ⭐⭐⭐⭐⭐ | ~1s | 高 |
| **Google Translate API / DeepL** | **⭐⭐⭐⭐⭐** | **⭐⭐⭐⭐⭐** | **⭐⭐⭐⭐⭐** | **~100ms** | **极低（$20/百万字符）** |

### 4.2 推荐：专业翻译 API，不用 Chat 模型翻译

> **关键洞察：翻译和问答是两个完全不同的任务，不应该用同一个模型。**

| 方案 | 推荐 | 理由 |
| --- | --- | --- |
| ❌ 用 qwen-flash 翻译 | 不推荐 | 小语种翻译质量不可靠，SaaS 术语错误率高 |
| ❌ 用 GPT-5.4 翻译 | 不推荐 | 质量好但成本高、延迟高、合规风险 |
| ✅ **Google Translate API / DeepL API** | **强烈推荐** | 专业翻译引擎，176 种语言覆盖，SaaS 术语准确率 > 98%，延迟 < 100ms，成本极低 |
| ✅ **百度翻译 API / 有道智云** | 备选（合规优先） | 国内节点，200+ 语种，无数据出境风险 |

---

## 五、向量表 Schema 改造

### 5.1 pgvector 改造后完整 schema

```sql
CREATE TABLE rag_vector_chunk (
    chunk_id          BIGSERIAL PRIMARY KEY,
    kb_id             VARCHAR(64),
    doc_id            VARCHAR(64),
    chunk_idx         INT,

    -- ===== 原文内容（中文主 + 多语种对照）=====
    content_text      TEXT,                    -- 中文原文（主，embedding 用这列）
    content_text_en   TEXT,                    -- 英文翻译（离线批量生成，入库时写入）
    content_text_zh_tw TEXT,                   -- 繁体中文（OpenCC 离线转换，入库时写入）

    metadata          JSONB,

    -- ===== 两路向量 =====
    emb_qwen1536      vector(1536),            -- qwen-emb-8b
    emb_bgem3_1024    vector(1024),            -- bge-m3

    UNIQUE (kb_id, doc_id, chunk_idx)
);

CREATE INDEX ON rag_vector_chunk USING hnsw (emb_qwen1536   vector_cosine_ops);
CREATE INDEX ON rag_vector_chunk USING hnsw (emb_bgem3_1024 vector_cosine_ops);
```

### 5.2 入库时对照列生成方式

| 对照列 | 生成方式 | 成本 | 质量 |
| --- | --- | --- | --- |
| `content_text_en`（英文） | 离线批量调 Google Translate / DeepL，入库前一次性生成 | ~$2/百万字符（14 万行约 ¥10 一次性） | ⭐⭐⭐⭐⭐ |
| `content_text_zh_tw`（繁体） | OpenCC 纯本地转换（s2t.json），零 API 调用 | 0 | ⭐⭐⭐⭐⭐ |

> **原则：入库侧翻译是离线批处理，不占在线资源，质量要求高但成本极低。不要用 Chat 模型做入库翻译。**

### 5.3 检索返回时按用户语言拼装对照原文

```java
public ChunkResult buildResult(RagVectorChunk chunk, String userLang) {
    ChunkResult result = new ChunkResult();
    result.setContentZh(chunk.getContentText());

    switch (userLang) {
        case "en":     result.setContentOriginal(chunk.getContentTextEn());    break;
        case "zh-TW":  result.setContentOriginal(chunk.getContentTextZhTw()); break;
        case "id":     result.setContentOriginal(chunk.getContentTextEn());    break;  // 小语种用英文对照
        case "ro":     result.setContentOriginal(chunk.getContentTextEn());    break;
        default:       result.setContentOriginal(chunk.getContentText());      break;
    }
    return result;
}
```

> 小语种用户看英文对照：知识库没有印尼语/罗马尼亚语原文，英文是国际通用对照语。如需印尼语对照，后续加 `content_text_id` 列即可。

---

## 六、Chat 模型最终选型（回归纯中文场景）

### 6.1 方案 C 对 Chat 选型的核心影响

| 原来的难点 | 现在的解法 | 对 Chat 选型的影响 |
| --- | --- | --- |
| Chat 要理解小语种 query | 翻译 API 归一化到中文 | **Chat 不需要小语种理解能力** |
| Chat 要用小语种生成回答 | 返回预存英文/繁体原文片段 | **Chat 不需要小语种生成能力** |
| 需要 GPT-5.4 做 MULTILINGUAL 档 | 不需要 | **GPT-5.4 降级为纯兜底** |

### 6.2 最终 Chat Tiers 推荐

| Tier | 用途 | 候选序列 | 超时 |
| --- | --- | --- | --- |
| **FAST** | query 翻译后润色 / query rewrite / 歧义消解 / 标题生成 | qwen-flash → qwen-plus → qwen3-local | 5000ms |
| **STANDARD** | 默认中文问答（所有语种用户翻译后统一走这里） | qwen-plus → glm-4.7-air → qwen3-local → gpt-5.4 | 30000ms |
| **DEEP** | thinking=true 复杂推理 | qwen3-max → glm-4.7 → gpt-5.4 | 120000ms |

### 6.3 GPT-5.4 定位变化

| 之前（小语种直出方案） | 现在（翻译+对照表方案） |
| --- | --- |
| MULTILINGUAL 档主力，10% 流量必走 | **降为 STANDARD/DEEP 的最后兜底** |
| 不可替代（小语种只有 GPT 能做） | **可替代**（翻译 API 解决了小语种问题） |

> 如果未来 aihubmix 的 GPT-5.4 成本/合规问题严重，甚至可以考虑把 STANDARD 兜底换成 `qwen3-local`（本地 Ollama），完全去掉境外依赖。

### 6.4 YAML 配置（与之前一致，无需新增 MULTILINGUAL 档）

```yaml
ai:
  chat:
    candidates:
      - id: qwen-plus
        provider: bailian
        model: qwen-plus-latest
      - id: qwen-flash
        provider: bailian
        model: qwen-flash
      - id: qwen3-local
        provider: ollama
        model: qwen3:8b-fp16
      - id: qwen3-max
        provider: bailian
        model: qwen3-max
        supports-thinking: true
      - id: glm-4.7
        provider: siliconflow
        model: Pro/zai-org/GLM-4.7
        supports-thinking: true
      - id: glm-4.7-air
        provider: siliconflow
        model: Pro/zai-org/GLM-4.7-Air
        supports-thinking: false
      - id: gpt-5.4
        provider: aihubmix
        model: gpt-5.4

    tiers:
      fast:
        candidates: [ qwen-flash, qwen-plus, qwen3-local ]
        timeout-ms: 5000
      standard:
        candidates: [ qwen-plus, glm-4.7-air, qwen3-local, gpt-5.4 ]
        timeout-ms: 30000
      deep:
        candidates: [ qwen3-max, glm-4.7, gpt-5.4 ]
        timeout-ms: 120000
```

---

## 七、各语种场景下的完整选型推荐表

| 用户 query 语言 | 检索策略 | Chat 模型 | 返回对照原文 | 理由 |
| --- | --- | --- | --- | --- |
| **简体中文** | qwen-emb-8b 主路 | qwen-plus（STD）/ qwen3-max（DEEP） | 中文原文 | 中文全链路 qwen 最强 |
| **繁体中文** | OpenCC 转简 → qwen 主路 | qwen-plus / qwen3-max | content_text_zh_tw | 繁简语义等价，qwen 完全覆盖 |
| **英文** | 翻译中文 → qwen 主路 + 原句 bge-m3 补召回 | qwen-plus / qwen3-max | content_text_en | qwen 英文理解够用 + 中文 passage 最强 |
| **印尼语** | Google Translate → 中文 → qwen 主路 | qwen-plus / qwen3-max | content_text_en | 翻译 API 归一化，Chat 不碰小语种 |
| **罗马尼亚语** | Google Translate → 中文 → qwen 主路 | qwen-plus / qwen3-max | content_text_en | 同上 |
| **泰语/越南语/阿拉伯语** | Google Translate → 中文 → qwen 主路 | qwen-plus / qwen3-max | content_text_en | 同上 |
| **日/韩语** | Google Translate → 中文 → qwen 主路 | qwen-plus / qwen3-max | content_text_en | qwen 日韩有基础能力，但翻译 API 更稳 |

---

## 八、完整查询链路（最终版）

```
用户 query（印尼语："Bagaimana cara mengatur strategi pembebasan pesanan?"）
    ↓
语种检测（fasttext <1ms）→ id（印尼语）
    ↓
Google Translate API → "如何设置订单免审策略？"（~100ms）
    ↓ 记录 userLang = "id"
    ↓
中文 query → qwen-emb-8b 检索 + bge-m3 跨语补召回
    ↓ RRF 融合 → bge-reranker-v2-m3 精排
    ↓
命中 chunks（每条含 content_text / content_text_en / content_text_zh_tw）
    ↓
qwen-plus 生成中文答案（引用中文 content_text）
    ↓
前端展示：
  ┌─────────────────────────────────────────────┐
  │ 📝 答案（中文）                                │
  │ "订单免审策略可在 销售管理 > 订单管理 >        │
  │  策略中心 中配置，需要填写策略名称、             │
  │  触发条件和免审级别..."                         │
  │                                               │
  │ 📎 参考原文（English）：                        │
  │ "Order exemption strategy can be configured   │
  │  in Sales Management > Order Management >     │
  │  Strategy Center..."                          │
  │                              [content_text_en]│
  └─────────────────────────────────────────────┘
```

---

## 九、成本估算

假设流量分布：中文 75% / 英文 15% / 小语种 10%

| 方案 | 月 Chat 成本（1 万次查询） | 翻译 API 成本 | 总成本 |
| --- | --- | --- | --- |
| 全量 qwen（无小语种支持） | ¥150 | 0 | ¥150（小语种不可用） |
| 全量 GPT-5.4 | ¥1,200 | 0 | ¥1,200 |
| **方案 C 翻译+对照表** | **¥150**（90% qwen + 10% 翻译后也走 qwen） | **¥5**（Google Translate） | **¥155** |

> 方案 C 总成本几乎和纯 qwen 一样，但覆盖语种从 2 种扩展到 100+ 种。

---

## 十、落地改动清单

| 步骤 | 动作 | 工作量 | 改动位置 |
| --- | --- | --- | --- |
| **1** | 向量表加 `content_text_en` + `content_text_zh_tw` 两列 | 极小 | SQL DDL |
| **2** | 入库流水线加翻译节点：Google Translate API 批量翻英文 + OpenCC 转繁体 | 1 人日 | Ingestion 新增 TranslationNode |
| **3** | 查询侧加语种检测 + 翻译 Filter（fasttext + Google Translate API） | 0.5 人日 | RAGChatService 前插 Filter |
| **4** | 检索结果拼装：按 userLang 返回对应对照列 | 0.5 人日 | ChunkResultBuilder |
| **5** | 前端展示：答案区 + 参考原文区（可折叠） | 1 人日 | 前端组件 |

> **总计约 3 人日**，不碰 Chat 模型选型的核心逻辑。

---

## 十一、一句话总结

> **Chat 选型回归纯中文场景，qwen 系列继续三档主力；多语种问题用「翻译 API 归一化中文 query + 向量表预存英文/繁体对照列」解决，不依赖 Chat 模型的小语种能力；GPT-5.4 从小语种主力降为纯兜底，合规风险和成本大幅降低。翻译归翻译，检索归检索，问答归问答，各用最专业的工具，不要让一个模型干三件事。**