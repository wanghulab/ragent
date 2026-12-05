# 大模型结构化输出的工程方案（四层防御）

> 适用场景：让 LLM 输出**机器可消费的结构化数据**（JSON），而不是给人看的自然语言。
>
> 本文解决的问题：模型时好时坏地加 Markdown 代码围栏、在 JSON 前后写解释、字段类型不对——
> 轻则解析异常，重则**静默降级**（返回空结果继续跑，全程不报错）。
>
> 项目内相关文档：
> - `docs/tasks/stage-0-json-parse-metrics.md`：失败率观测的具体实现设计（暂不实施）
> - `docs/progress-log.md`：本项目现状调研的取证记录

---

## 0. 为什么这是一个"工程问题"而不是"提示词技巧问题"

项目里有 5 处"让 LLM 出 JSON 再喂给代码"的场景：

| 调用点 | 用途 |
|---|---|
| `DefaultIntentClassifier` | 意图打分 `[{"id","score","reason"}]` |
| `MultiQuestionRewriteService` | 改写 + 子问题拆分 |
| `AmbiguityLLMChecker` | 歧义判断 |
| `LLMMcpParameterExtractor` | MCP 工具参数提取 |
| `JsonResponseParser` | 摄取阶段的通用 JSON 解析 |

共同点：**格式一崩，业务逻辑跟着崩**。而在这套代码里，崩的方式是**静默降级**——
`DefaultIntentClassifier.parseScores` 的注释写得很直白：

> 解析意图打分，按 score 降序返回；**任何解析失败/畸形均返回空列表**

于是意图识别失效、走全库检索、效果变差，但**不报错**，只在日志留一条 warn。
这就是为什么必须把它当工程问题系统性解决，而不是"在提示词里加一句请返回 JSON"。

---

## 1. 四层防御模型

```
① 提示词约束     提高概率，到不了 100%
② 模型侧约束     根除语法错，100% 但绑 provider
③ 解析侧容错     兜住变体，成本最低
④ 兜底重试       兜住残留，用延迟和钱换
─────────────────────────────────────
   观测层贯穿全部：先量化，再决定投哪层
```

| 层 | 解决 | 保证强度 | 成本 | 失效场景 |
|---|---|---|---|---|
| ① 提示词 | 概率 | 概率性（~95%） | 极低 | 模型偏置强、换模型就变 |
| ② 约束解码 | 语法 | 确定性（100%） | 中，绑定 provider | provider 不支持、schema 受限 |
| ③ 解析容错 | 变体 | 覆盖已知形态 | 极低 | 未见过的变体 |
| ④ 重试 | 残留 | 概率性 | 高（延迟×2、成本×2） | 截断型失败、语义错误 |
| 观测 | 决策依据 | — | 低 | — |

**四层不是互斥选择，是纵深防御。** 生产常见组合：
提示词 + 解析容错永远在线，约束解码按 provider 能力开关，重试兜底并设上限，观测贯穿全部。

---

## 2. 第 1 层：提示词约束

### 2.1 八条技巧（按效果排序）

| # | 技巧 | 说明 |
|---|---|---|
| 1 | **给完整输出样例（few-shot）** | 比抽象描述有效一个数量级 |
| 2 | **给反例** | 明确"不要用 ` ```json ` 包裹""不要在 JSON 前后加解释"，并展示错误示范 |
| 3 | **字段硬约束** | 每个字段写清类型、取值范围、是否必填、枚举值 |
| 4 | **降低 temperature** | 0~0.2，格式遵循度显著提升 |
| 5 | **格式要求放首尾** | 长提示词中开头与结尾的指令权重最高（recency bias） |
| 6 | **限制自由文本字段长度** | JSON 里放长自由文本是转义错误的主要来源 |
| 7 | **确保 max_tokens 足够** | JSON 被截断 = 语法错误，重试也白搭 |
| 8 | **不要要求"先推理再输出"** | 思维链会带解释文字，破坏纯 JSON |

### 2.2 本项目现状诊断

**已经做得好的部分：**

- `intent-classifier.st`：字段说明 + 3 个输出示例（正常 / 歧义 / 空数组）+ "只输出 JSON 数组，无其他文字"
- `user-question-rewrite.st`：输出模板 + 5 个示例 + "严格返回 JSON，不要额外文字"
- 两处调用都已设 `temperature(0.1D)`（`DefaultIntentClassifier:152`、`MultiQuestionRewriteService:151`）
  —— 技巧 4 这条杠杆已经拉到底了

**仍然缺的三样：**

**① 缺反例。** 现在只有"应该输出什么"，没有"绝对不要输出什么"：

````text
## 禁止的输出形态
❌ 不要用 Markdown 代码块包裹：
```json
[...]
```
❌ 不要在 JSON 前后添加解释：
好的，结果如下：[...]
````

**② `reason` 字段是最大的转义风险源。**

意图分类要求输出：

```json
{"id": "biz-oa-intro", "score": 0.92, "reason": "问题询问 OA 系统整体功能，直接对应系统介绍分类"}
```

`reason` 是**长自由文本**。模型一旦写出引号、换行、中英文引号混用，JSON 立刻破裂。
**JSON 格式失败的最大单一来源就是长自由文本字段。**

改法（二选一）：

- 限制：`reason` 不超过 30 字，不得包含引号或换行符
- 或者下游不用就删掉这个字段，少一个坑

**③ `score` 缺类型硬约束。** 现在写"数值，范围 0-1"，模型仍可能输出 `"score": "0.92"` 或 `"高分"`：

```text
score 必须是 JSON 数字类型（不是字符串），取值 0 到 1 之间，保留两位小数
```

---

## 3. 第 2 层：模型侧约束（约束解码）

### 3.1 两个强度档位

| 参数 | 保证 | 不保证 |
|---|---|---|
| `{"type": "json_object"}` | 输出是**合法 JSON** | 字段名、类型、多余字段 |
| `{"type": "json_schema", ..., "strict": true}` | 输出**严格符合 schema** | 值的语义正确性 |

### 3.2 请求体（OpenAI 兼容协议）

```json
{
  "model": "qwen-plus",
  "messages": [ ... ],
  "response_format": {
    "type": "json_schema",
    "json_schema": {
      "name": "intent_scores",
      "strict": true,
      "schema": {
        "type": "array",
        "items": {
          "type": "object",
          "properties": {
            "id":     { "type": "string" },
            "score":  { "type": "number", "minimum": 0, "maximum": 1 },
            "reason": { "type": "string", "maxLength": 60 }
          },
          "required": ["id", "score", "reason"],
          "additionalProperties": false
        }
      }
    }
  }
}
```

### 3.3 原理：约束解码（constrained decoding）

这是整个方案的核心机制：

```
1. 服务端把 JSON Schema 编译成有限状态机（FSM）或文法（CFG）
2. 每生成一个 token 前，状态机算出「当前位置合法的 token 集合」
3. 集合之外的所有 token，logits 置为 -∞
4. 模型在概率上就不可能吐出反引号、解释文字、错误字段名
```

**因此它不是"提示模型别加围栏"，而是"模型没有能力加围栏"。**
提示词把失败率从 30% 降到 5%，约束解码把它降到 0——这是量变与质变的区别。

### 3.4 六个必须知道的坑

| 坑 | 说明 |
|---|---|
| **首 token 延迟增加** | schema 编译 + 状态机构建，首次调用多几十毫秒 |
| **语义质量可能下降** | 模型被迫填满 `required` 字段时可能**编造内容**。语法满分，语义垃圾 |
| **`strict: true` 有 schema 限制** | 通常要求字段全部 `required`、`additionalProperties: false`，不支持部分关键字（复杂 `oneOf` 嵌套等） |
| **provider 支持度差异巨大** | 见 3.5，必须逐个实测 |
| **流式输出变麻烦** | JSON 要等完整才能解析，增量处理需流式 JSON parser |
| **只解决语法，不解决语义** | `{"id":"不存在的节点","score":2.5}` 语法合法、业务错误 |

### 3.5 Provider 支持度（须自行实测，不要只信文档）

| Provider | `json_object` | `json_schema` 严格模式 |
|---|---|---|
| OpenAI | ✅ | ✅ |
| 阿里百炼 DashScope 兼容层 | ✅ | ⚠️ 部分模型，需实测 |
| SiliconFlow | ✅ | ⚠️ 需实测 |
| Ollama | ✅（`format: "json"`） | ⚠️ 新版支持传 schema |
| vLLM / SGLang 自建 | ✅（`guided_json`） | ✅ |

实测方法：

```bash
curl https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"model":"qwen-plus","messages":[{"role":"user","content":"输出 {\"a\":1}"}],
       "response_format":{"type":"json_object"}}'
```

返回 200 且内容为纯 JSON → 支持；返回 400 → 该 provider 只能走第 1/3/4 层。

### 3.6 本项目接入路径

| 步骤 | 位置 |
|---|---|
| 1. 请求对象加字段 | `framework/.../convention/ChatRequest.java` 加 `responseFormat`（或 `jsonMode: Boolean`） |
| 2. 组装请求体时带入 | 各 provider body 组装处，最好在 `AbstractOpenAIStyleChatClient` 统一处理 |
| 3. 调用方传参 | 5 个结构化输出场景 |
| 4. **降级保护（必须）** | provider 返回 400 时自动重发一次「不带 response_format」的请求 |

第 4 步是关键：**不支持 structured output 的 provider 必须能优雅降级**，
否则这个改造会收窄系统的模型兼容性——换模型就全线崩。

---

## 4. 第 3 层：解析侧容错

### 4.1 现状：`stripMarkdownCodeFence`

```java
private static final Pattern LEADING_CODE_FENCE  = Pattern.compile("^```[\\w-]*\\s*\\n?");
private static final Pattern TRAILING_CODE_FENCE = Pattern.compile("\\n?```\\s*$");
```

只处理**首尾**围栏（锚定 `^` / `$`）。能力边界：

| 模型输出形态 | 能否处理 |
|---|---|
| ` ```json\n[...]\n``` ` | ✅ 能 |
| 纯净 JSON | ✅ 不受影响 |
| `好的，结果如下：{...}` | ❌ 不能 |
| ` ```json\n{...}\n```\n以上是结果` | ❌ 尾部锚定匹配不到 |
| 围栏套围栏 | ❌ 只剥一层 |
| JSON 被截断 | ❌ 无法修复 |

### 4.2 三招补充（成本都极低）

| 手段 | 处理什么 | 说明 |
|---|---|---|
| **括号匹配提取子串** | 前后带解释文字 | 从第一个 `{` / `[` 开始按括号配对找结束位置，只取中间。**能覆盖约 90% 的这种变体，远强于正则首尾锚定** |
| **去尾逗号** | `[{"a":1},]` | JSON 不允许尾逗号 |
| **去 BOM / 零宽字符** | 不可见字符 | 会让解析器报 `unexpected character` |

---

## 5. 第 4 层：兜底重试

### 5.1 只对语法错误重试

| 失败类型 | 重试有意义吗 | 原因 |
|---|---|---|
| `JsonSyntaxException`（围栏、前后文字、尾逗号） | ✅ 有 | 模型第二次有机会改对 |
| 解析成功但字段缺失 / 类型错 | ❌ 通常没有 | 模型理解错了任务，重试大概率重复错误 |
| 输出被 `max_tokens` 截断 | ❌ 完全没有 | 每次都断在同一位置，应改 `maxTokens` 而不是重试 |

**第三条是最容易误判的**：日志里看到"JSON 解析失败"，第一反应是重试，
实际是 token 预算不够——看 `finish_reason == "length"` 就能区分。

### 5.2 重试消息模板

只说"格式错了"效果差，要带**错误位置**和**期望结构**：

```text
你的上一次输出无法被 JSON 解析：
<原始输出>

错误：Unexpected character '`' at position 0
期望：一个 JSON 数组，元素为
      {"id": "string", "score": number, "reason": "string（≤30 字，无引号无换行）"}

请只输出修正后的 JSON，不要任何其他内容。
```

### 5.3 上限与指标

- `maxRetries = 1`（1 次即可，2 次以上收益递减、成本线性增长）
- 两个计数器：`retryAttempted` / `retrySucceeded`
- **`retrySucceeded / retryAttempted` = 重试有效性**。
  若只有 20% 能救回来，说明该模型不擅长这个任务，加重试就是烧钱，应该换模型或改 prompt

---

## 6. 观测层（贯穿全部）

### 6.1 必须同时记分母

「失败 3 次」在 3 次调用里是 100%，在 3000 次里是 0.1%——结论完全相反。

每个场景记录三个值：`attempts` / `failures` / `failureRate`。

### 6.2 失败率决定投哪层

| 失败率 | 结论 | 动作 |
|---|---|---|
| **0%** | 格式不是问题 | 什么也别做 |
| 1~3% | 偶发 | 升级解析容错（第 3 层），不值得多打一次模型 |
| 5~15% | 真实问题 | 上 `response_format`（第 2 层），重试兜底 |
| >20% | 模型/prompt 不适合该任务 | 先查 prompt 与样例；重试只会让成本翻倍 |

### 6.3 比失败率更有价值的：失败形态归类

日志里保存失败样本前 300 字，按形态归类：

| 形态 | 指向的层 |
|---|---|
| 全被围栏包住 | 第 3 层（解析容错变体没覆盖） |
| JSON 前后有解释文字 | 第 3 层（括号匹配提取） |
| 字段缺失 / 类型错 | **不是格式问题**，是 prompt 或模型能力问题，重试也救不了 |
| 输出被截断 | 调 `maxTokens`，与前三层无关 |

具体实现设计见 `docs/tasks/stage-0-json-parse-metrics.md`。

---

## 7. 本项目现状调研（2026-12-05）

| 项 | 结论 | 证据 |
|---|---|---|
| 是否用 `response_format` | **完全没有** | 全仓搜 `response_format` / `json_object` / `json_schema` 零匹配 |
| 是否有原生 tool calling | **没有** | `ChatRequest.enableTools` 是死字段：仅 `framework/.../ChatRequest.java:123` 定义，全仓无消费方 |
| MCP 工具如何调用 | **手搓版** | `LLMMcpParameterExtractor` 用 prompt + JSON 解析抽参，再 `McpClientToolExecutor.execute(Map)`；模型并不"决定"调用工具 |
| 解析失败后是否重试 | **不重试** | `DefaultIntentClassifier` / `JsonResponseParser` 无任何 retry，直接返回空列表 |
| 现有防御 | 提示词约束 + 首尾围栏清洗 + 兜底返回空 | 见 `LLMResponseCleaner` 的 5 个调用点 |
| temperature | 已是 `0.1` | `DefaultIntentClassifier:152`、`MultiQuestionRewriteService:151` |

**结论**：当前处于 **第 1 层（部分）+ 第 2 层（无）+ 第 3 层（最弱形态）+ 第 4 层（无）+ 观测（无）**。
最薄弱的不是提示词，而是**观测缺失**——没人知道失败率是多少。

---

## 8. 落地优先级（本项目视角）

| 顺序 | 动作 | 所属层 | 成本 | 理由 |
|---|---|---|---|---|
| 1 | 升级解析容错（加括号匹配提取、去尾逗号、去 BOM） | ③ | 半天 | 最便宜，立即见效 |
| 2 | 加反例 + 限制 `reason` 长度 + `score` 类型硬约束 | ① | 半天 | 掐掉最大转义风险源 |
| 3 | 失败率观测（分子/分母 + 形态归类） | 观测 | 半天 | 没有数据不能判断后面该不该投 |
| 4 | 按 provider 实测并接入 `response_format` + 降级保护 | ② | 2~3 天 | 效果最好，但有兼容性风险 |
| 5 | 重试 1 次 + 重试有效性指标 | ④ | 1 天 | **只有失败率 >5% 才值得** |

**注意顺序**：重试排最后。它是"用钱和时间换格式"，前面几层做完、失败率仍高于阈值时才值得上。

---

## 9. 反模式清单（明确不该做的）

| 反模式 | 为什么错 |
|---|---|
| **不观测就加重试** | 失败率可能是 0%，投入全是浪费；也可能 30%，重试只能救一部分且每次多打一次模型 |
| **对所有失败都重试** | 语义错误、截断错误重试无效，纯烧钱 |
| **只靠正则硬啃所有格式异常** | 围栏变体无穷，"前后带解释文字"用括号匹配才对症 |
| **以为 temperature=0 就能保证格式** | 降温度只提高概率，模型仍可能加围栏（本项目已 0.1，问题依旧存在） |
| **上了 json_schema 就删掉解析容错** | provider 降级、模型切换、流式截断都可能绕过约束，容错层必须保留 |
| **把"JSON 能解析"当成"输出正确"** | 语法合法但字段值错、id 不存在、score 越界，都要靠评测发现 |

---

## 10. 上线检查清单

- [ ] 提示词含：完整样例 + **反例** + 字段类型/范围硬约束
- [ ] 自由文本字段有限长要求（如 `reason ≤ 30 字，无引号无换行`）
- [ ] `maxTokens` 足够容纳完整输出（避免截断型"格式错误"）
- [ ] 解析容错覆盖：首尾围栏、括号匹配提取、尾逗号、BOM
- [ ] 失败计数同时记录**分母**（attempts）与分子（failures）
- [ ] 失败样本落日志（截断到 300 字）用于形态归类
- [ ] 若启用 `response_format`：逐 provider 实测 + 400 时自动降级
- [ ] 若启用重试：`maxRetries=1`、排除截断、记录 `retrySucceeded/retryAttempted`
- [ ] 区分「语法失败」与「语义错误」，后者不进重试路径

---

## 11. 一句话总结

| 层 | 解决 | 一句话 |
|---|---|---|
| ① 提示词 | 概率 | "告诉它要什么"——能到 95%，到不了 100% |
| ② 约束解码 | 语法 | "让它没能力输出错的"——100%，但绑 provider |
| ③ 解析容错 | 变体 | "它做错了也别崩"——最便宜 |
| ④ 重试 | 残留 | "再给它一次机会"——用延迟和钱换 |
| ⑤ 观测 | 决策 | "先量化，再决定投哪层"——没有它，前四层都是盲投 |
