# 方案存档：LLM 结构化输出解析失败观测

> **状态：设计已定稿，暂不实施。**
>
> 存档时间：2026-12-05
> 决策：方案已评审，**不进入实现**。理由——当前阶段 0 的目标是建立观察能力与基线，
> 不是修复格式健壮性；在没有失败率数字之前投入任何加固都是盲投。
>
> **重新启用的触发条件**（满足任一条就回来做）：
> 1. 阶段 0 的问询里出现"意图没命中""改写没生效"这类疑似降级现象
> 2. 日志里 `LLM 返回了非预期的 JSON 格式` 或 `JSON 解析失败` 反复出现
> 3. 换模型 / 换 provider 之后效果明显变差
> 4. 准备上 `response_format` 或 tool calling 之前，需要一份基线失败率
>
> 本文档保留完整的实现设计（含可直接照抄的代码），届时无需重新设计。

> 目的：**用数字回答"JSON 格式问题到底多不多"**，再决定要不要加重试 / 上 response_format。
>
> 关键认知：**只记失败数没有意义，必须同时记总调用数**。
> 「失败 3 次」在 3 次调用里是 100%，在 3000 次里是 0.1%——结论完全相反。

---

## 设计要点（先理解再动手）

| 决策 | 选择 | 理由 |
|---|---|---|
| 埋点位置 | 只埋 2 处热路径：`MultiQuestionRewriteService`、`DefaultIntentClassifier` | 每次提问必走这两个，覆盖面足够，改动面最小 |
| 放哪个模块 | **bootstrap**，不放 infra-ai | 放 bootstrap 不用 `install`（run 模块自己会编译）；放 infra-ai 会踩上次那个「改了不生效」的坑 |
| 只记异常够吗 | **不够** | 解析成功但结构不对（返回 `{...}` 而代码期望数组）也是格式问题，但它**不抛异常**，只记异常会低估失败率 |
| 怎么读结果 | 加一个 GET 接口返回快照 | 比数日志行快，也能看到分母 |

---

## 改动一：新增计数器类

新建 `bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/support/JsonParseMetrics.java`：

```java
package com.nageoffer.ai.ragent.rag.support;

import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * LLM 结构化输出解析统计。
 * <p>
 * 只有同时记录「尝试次数」和「失败次数」才能算出失败率——单看失败数无法判断严重程度。
 * 失败包含两类：解析抛异常、解析成功但结构不符合预期。
 */
@Slf4j
public final class JsonParseMetrics {

    private JsonParseMetrics() {
    }

    private static final class Stat {
        final AtomicLong attempts = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
    }

    private static final Map<String, Stat> STATS = new ConcurrentHashMap<>();

    private static Stat stat(String scene) {
        return STATS.computeIfAbsent(scene, k -> new Stat());
    }

    /** 解析前调用，累计分母 */
    public static void recordAttempt(String scene) {
        stat(scene).attempts.incrementAndGet();
    }

    /** 解析失败调用：抛异常、或结构不符合预期都走这里 */
    public static void recordFailure(String scene, String raw, String reason) {
        Stat s = stat(scene);
        long fails = s.failures.incrementAndGet();
        long total = s.attempts.get();
        double rate = total <= 0 ? 0.0 : fails * 100.0 / total;
        log.warn("JSON 解析失败 [{}] {}/{} ({}%) 原因={} 原始响应={}",
                scene, fails, total, String.format("%.1f", rate), reason, preview(raw));
    }

    /** 供接口读取的快照 */
    public static Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        STATS.forEach((scene, s) -> {
            long total = s.attempts.get();
            long fails = s.failures.get();
            double rate = total <= 0 ? 0.0 : fails * 100.0 / total;
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("attempts", total);
            one.put("failures", fails);
            one.put("failureRate", String.format("%.1f%%", rate));
            out.put(scene, one);
        });
        return out;
    }

    private static String preview(String raw) {
        if (raw == null) {
            return "null";
        }
        String s = raw.replaceAll("\\s+", " ").trim();
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }
}
```

> 注意 `preview` 截断 300 字符：原始响应要进日志，但不要把整段塞进去。

---

## 改动二：埋点 `MultiQuestionRewriteService`

文件：`bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/rewrite/MultiQuestionRewriteService.java`

方法 `parseRewriteAndSplit(String raw)`，改 3 个地方：

**① 方法体第一行加场景常量**（放在 `try` 之前）：

```java
private static final String METRIC_SCENE = "rewrite";
```

**② `try` 的第一行记分母**：

```java
try {
    JsonParseMetrics.recordAttempt(METRIC_SCENE);          // ← 新增
    String cleaned = LLMResponseCleaner.stripMarkdownCodeFence(raw);
    JsonElement root = JsonParser.parseString(cleaned);
```

**③ `!root.isJsonObject()` 这个分支也要记**（它不抛异常，但同样是格式问题）：

```java
    if (!root.isJsonObject()) {
        JsonParseMetrics.recordFailure(METRIC_SCENE, raw, "顶层不是 JSON 对象");   // ← 新增
        return null;
    }
```

**④ 原有的 `catch` 块里加一行**：

```java
} catch (Exception e) {
    JsonParseMetrics.recordFailure(METRIC_SCENE, raw, e.getClass().getSimpleName() + ": " + e.getMessage());  // ← 新增
    // ...原有日志/返回保持不动
}
```

---

## 改动三：埋点 `DefaultIntentClassifier`

文件：`bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/intent/DefaultIntentClassifier.java`

方法 `parseScores(String raw, IntentTreeData data, String question)`，同样 4 处：

**① 场景常量**：

```java
private static final String METRIC_SCENE = "intent-classifier";
```

**② `try` 第一行**：

```java
try {
    JsonParseMetrics.recordAttempt(METRIC_SCENE);          // ← 新增
    String cleanedRaw = LLMResponseCleaner.stripMarkdownCodeFence(raw);
```

**③ 那个 `else` 分支**（代码里已有 `log.warn("LLM 返回了非预期的 JSON 格式...")`）加：

```java
} else {
    JsonParseMetrics.recordFailure(METRIC_SCENE, raw, "既不是数组也不是 {results:[...]}");  // ← 新增
    log.warn("LLM 返回了非预期的 JSON 格式, 原始响应: {}", LogSafe.preview(raw));
    return List.of();
}
```

**④ `catch` 块加一行**：

```java
} catch (Exception e) {
    JsonParseMetrics.recordFailure(METRIC_SCENE, raw, e.getClass().getSimpleName() + ": " + e.getMessage());  // ← 新增
    // ...原有保持不动
}
```

---

## 改动四：加读取接口

文件：`bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/eval/EvalController.java`

在类里加一个方法（这个 Controller 已被 `ragent.eval.enabled=true` 条件装配，正好复用）：

```java
import com.nageoffer.ai.ragent.rag.support.JsonParseMetrics;
import java.util.Map;

/**
 * LLM 结构化输出解析统计：失败率的分母与分子
 */
@GetMapping("/rag/eval/json-parse-stats")
public Result<Map<String, Object>> jsonParseStats() {
    return Results.success(JsonParseMetrics.snapshot());
}
```

---

## 编译与重启

**新类在 bootstrap 模块，不需要 `install`**（`spring-boot:run` 会自己编译 run 模块的源码）。

```powershell
# 停掉当前后端，然后
cd "F:\Project Repository\ragent"
.\mvnw.cmd -pl bootstrap spring-boot:run
```

> 如果之后你把这个类挪到 `infra-ai`，那就必须先 `.\mvnw.cmd -DskipTests install` —— 上次的坑。

---

## 怎么观察（关键一步：制造分母）

**跑一遍评测脚本**，它会逐条打 `/rag/eval`，每次都会触发改写 + 意图分类，自动产生 30 次调用：

```powershell
cd "F:\Project Repository\ragent"
python scripts/eval_retrieval.py --tag after-json-metrics
```

然后读快照：

```powershell
$tok = (Invoke-RestMethod "http://localhost:9090/api/ragent/auth/login" -Method Post `
  -Body '{"username":"admin","password":"admin"}' -ContentType "application/json").data.token
Invoke-RestMethod "http://localhost:9090/api/ragent/rag/eval/json-parse-stats" `
  -Headers @{ Authorization = $tok } | ConvertTo-Json -Depth 5
```

期望看到类似：

```json
{
  "rewrite":            { "attempts": 30, "failures": 1, "failureRate": "3.3%" },
  "intent-classifier":  { "attempts": 30, "failures": 0, "failureRate": "0.0%" }
}
```

---

## 怎么判读（先定标准，再看数字，避免自我说服）

| 失败率 | 结论 | 动作 |
|---|---|---|
| **0%** | 格式不是问题 | **什么也别做**。加重试是纯浪费 |
| 1~3% | 偶发 | 优先升级清洗规则（处理 JSON 前后带解释文字），不值得多打一次模型 |
| 5~15% | 真实存在的问题 | 上 `response_format`（能上的 provider），重试作为兜底 |
| >20% | 该模型/该 prompt 不适合这个任务 | 先查 prompt 与样例，别急着加重试——重试只会把成本翻倍 |

> 注意：`attempts` 是"解析调用次数"，不等于"用户提问次数"。
> 若某个场景内部会对同一问题多次调用（例如重试或多次分类），分母会偏大，解读时要留意。

---

## 记录表（填完发我，我写进 progress-log）

| 场景 | attempts | failures | failureRate | 失败样本（原始响应前 100 字） |
|---|---|---|---|---|
| rewrite | | | | |
| intent-classifier | | | | |

另外记两件事：
1. 日志里 `JSON 解析失败 [...]` 的原始响应，**按形态归类**（全被围栏包？前后有解释文字？字段缺失？）——这比失败率本身更有价值
2. `eval_retrieval.py` 这一轮的指标数字，作为后续对比基线

---

## 为什么先做这个而不是直接加重试

加重试是**用延迟和钱去换格式**。在没有失败率数字的情况下：
- 失败率 0% → 白花钱
- 失败率 30% → 重试也只能救一部分，且每次提问都多打一次模型，延迟翻倍

而观测的成本是**几十行代码 + 一次重启**。先量化，再决策，这是工程判断的基本顺序。

---

# 附录 A：三条技术路线的取舍（调研结论）

## A.1 三种做法对比

| 方案 | 本质 | 优点 | 代价 | 适用 |
|---|---|---|---|---|
| **`response_format`（服务端约束解码）** | 生成时把不合语法的 token 概率压到 0 | 从根上不给你犯错机会；不增加调用次数 | 依赖 provider 支持；`json_schema` 严格模式各家不一 | 主力方案 |
| **原生 Function Calling** | 模型返回 `tool_calls`，arguments 保证合法 JSON | 顺带解决"要不要调工具"；省掉独立抽参调用 | 需改 `ChatClient` 返回类型、多轮循环、schema 转换 | 做 agent 能力时 |
| **Retry-with-feedback（把错误喂回去）** | 解析失败 → 带错误信息再请求一次 | 零 provider 依赖；实现最短 | **延迟与成本翻倍**；不保证成功；故障率高时会雪崩 | 兜底方案 |

**关键区分**：前两者是"事前根除"，后者是"事后补救"。`stripMarkdownCodeFence` 属于"事后补救"里最便宜的一种。

## A.2 本项目当前现状（调研结论，2026-12-03）

| 项 | 结论 | 证据 |
|---|---|---|
| 是否用 `response_format` | **完全没有** | 全仓搜 `response_format` / `json_object` / `json_schema` 零匹配 |
| 是否有原生 tool calling | **没有** | `ChatRequest.enableTools` 是死字段，全仓仅定义、无人消费 |
| MCP 工具如何调用 | **手搓版**：代码先判断要不要调，再用一次 LLM 调用抽参数 | `LLMMcpParameterExtractor` 用 prompt 让模型吐 JSON，再 `McpClientToolExecutor.execute(Map)` |
| 解析失败后是否重试 | **不重试** | `DefaultIntentClassifier` / `JsonResponseParser` 无任何 retry 逻辑，直接返回空列表 |
| 现有防御 | prompt 约束 + `stripMarkdownCodeFence` 清洗 + 兜底返回空 | 见 `LLMResponseCleaner` 的 5 个调用点 |

**关于一处已回滚的本地批注**：调研期间用户曾在 `MultiQuestionRewriteService` 第 162 行手写
`//缺少json格式校验，非json格式解析可能会报错，可以增加重试`，**已于 2026-12-05 11:05 自行回滚**，
未进入任何提交。记录在此仅为说明该结论来源，当前代码中不存在此行。

## A.3 推荐落地顺序（届时参照）

```
1. 观测      解析失败计数（本文档主体）—— 先拿到失败率
2. 加固      升级清洗：JSON 前后带解释文字、多层围栏
3. 根除      按 provider 能力上 response_format（json_object 起步）
4. 兜底      不支持 response_format 的 provider 用 retry-with-feedback
5. 重构      真要做 agent 能力时，再上原生 function calling（顺带激活 enableTools）
```

## A.4 顺带记录：`stripMarkdownCodeFence` 的能力边界

它只处理**首尾**围栏（正则锚定 `^` / `$`），因此：

| 模型输出形态 | 能否处理 |
|---|---|
| ` ```json\n[...]\n``` ` | 能 |
| 纯净 JSON | 不受影响 |
| `好的，结果如下：{...}` | **不能**，解析失败 |
| ` ```json\n{...}\n```\n以上是结果` | **不能**，尾部锚定匹配不到 |
| 围栏套围栏 | 只剥一层 |

这条边界就是"第 2 步加固"要补的部分。
