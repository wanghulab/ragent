# 任务单 · 阶段 2：关键词通道（你自己动手）

> 这份是给你照着做的，不是给 AI 代跑的。每一步都写了「你应该看到什么」和「卡住往哪看」。
> 做完把最后的记录表发我，我记进 `docs/progress-log.md`。
> 目标不是"跑通"，是**能用数字说清 keyword 通道比 vector 强在哪、弱在哪**。

---

## 0. 当前系统状态（交接，先确认再动手）

上一轮 AI 已经把下面这些做完了，你从"关键词通道"开始接手。逐项核对，不对就先停下：

| 项 | 当前状态 | 怎么核对 |
|---|---|---|
| 后端 | 已起在 9090（`java -jar`，配置见 `git log -1`） | 浏览器开 `http://localhost:9090/api/ragent/auth/login` 不该是 404 |
| 语料 | `learn_demo` 库 51 篇 / 194 chunk / 194 条 1024 维向量 | 见下方"核对 SQL/接口" |
| 评测集 | `evals/cases.json` 30 条（15 单文档 / 10 跨文档 / 5 负样本） | `python -c "import json;print(len(json.load(open('evals/cases.json',encoding='utf-8'))['cases']))"` |
| 基线 | `evals/runs/20261202-223931_A-vector-rerank-on.json` | 用编辑器打开看 `summary` |
| ES | 8.11.0，**无 IK 插件**，`rag_keyword_store` 索引**尚不存在** | `GET sop-18:9200/_cat/indices` |
| 配置 | 只有向量通道开，`rag.keyword.type: none` | 看 `bootstrap/src/main/resources/application.yaml` 的 `rag.keyword` 段 |

核对接口（PowerShell）：

```powershell
$base = "http://localhost:9090/api/ragent"
$t = (Invoke-RestMethod "$base/auth/login" -Method Post -Body (@{username='admin';password='admin'} | ConvertTo-Json) -ContentType 'application/json').data.token
$h = @{ Authorization = $t }
(Invoke-RestMethod "$base/knowledge-base?page.current=1&page.size=50" -Headers $h).data.records | Select-Object name, collectionName, documentCount
```

> 上一轮的提交是 `fb161896`（代码+配置+基线）和 `99c53102`（文档留痕）。想看懂改了什么都用 `git show`；
> 想推倒重来也随时可以，但**先看懂再决定**——这是学习项目，不是交付项目。

---

## 1. 先读代码（30 分钟，动手前必做）

按这个顺序读，边读边在纸上画调用关系：

| 顺序 | 文件 | 带着什么问题读 |
|---|---|---|
| 1 | `bootstrap/.../rag/core/retrieval/es/EsKeywordIndexService.java` | 索引是在**入库时**写还是**查询时**写？分词器从哪读？ |
| 2 | `bootstrap/.../rag/core/retrieval/MultiChannelRetrievalEngine.java` | 多通道是并行还是串行？某个通道超时会怎样？ |
| 3 | `bootstrap/.../rag/core/retrieval/post/FusionPostProcessor.java` | RRF 里 k 的作用是什么？只有一个通道时它做了什么？ |
| 4 | `bootstrap/.../rag/config/validation/RetrievalChannelConfigValidator.java` | 为什么两个开关必须成对改？fail-fast 抛在哪一行？ |

读完必须能回答（答不上就回去看）：

1. **关键词索引是入库时写的**，那么"先入库、后开 keyword"会发生什么？这决定了你第 3 步为什么要补索引。
2. `channel-weights.keyword = 1.0`，如果关键词只召回 1 条、向量召回 20 条，RRF 之后这条会排在多前？
3. 为什么要用 RRF 而不是"把两路分数加起来"？（提示：BM25 分数和余弦相似度量纲完全不同）

---

## 2. 动手：开关键词通道（先用 standard 分析器）

### 2.1 为什么不装 IK

ES 在 `sop-18`（192.168.1.18）上，且 SSH 钥匙进不去。所以本阶段先用 `standard`：
中文会被切成**单字**（"研发物料" → 研发/物料 都会变成单字），召回质量一定变差。
**这本身是实验的一部分**：它正好量化了"分词器值多少钱"。

### 2.2 先验证分词器差异（1 分钟，很直观）

```powershell
# standard 怎么切中文
Invoke-RestMethod "http://sop-18:9200/_analyze" -Method Post -ContentType "application/json" -Body '{"analyzer":"standard","text":"研发物料类型"}'
```

看返回的 `tokens`：你会看到一长串单字。这就是关键词通道拿到的"词"。

### 2.3 起服务（不重新打包的写法）

改配置要重新 `mvn package`，但我们只切开关，用命令行覆盖更快：

```powershell
# 先停掉旧进程
Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
  Where-Object { $_.CommandLine -match "bootstrap-" } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force }

# 起服务：keyword 开、vector 先留着
java -jar bootstrap\target\bootstrap-0.0.1-SNAPSHOT.jar `
  --rag.keyword.type=es `
  --rag.search.channels.keyword.enabled=true `
  --rag.keyword.es.analyzer=standard `
  --rag.keyword.es.search-analyzer=standard
```

**你应该看到**：`Started RagentApplication`。
**如果启动失败**：大概率是 `RetrievalChannelConfigValidator` 在报"开关不成对"或"analyzer 不可用"——这正好是你第 1 步读的那个校验器，对着堆栈找它抛错的判断分支。

### 2.4 确认索引建出来了

```powershell
Invoke-RestMethod "http://sop-18:9200/_cat/indices?format=json" | Where-Object { $_.index -eq 'rag_keyword_store' }
Invoke-RestMethod "http://sop-18:9200/rag_keyword_store/_mapping"
```

**你应该看到**：索引存在，且 mapping 里的 analyzer 是 `standard`。
**如果 mapping 里是 `ik_max_word`**：说明索引在你覆盖配置之前已被创建过，需要先删索引（`DELETE /rag_keyword_store`）再重启。

---

## 3. 补索引：把已入库的 51 篇写进 ES

这是本任务最容易卡住的地方，也是最有价值的一段调试。

**背景**：索引是在入库时写的，你这 51 篇是在 keyword 关闭时入库的，所以 ES 里是空的。
**先看数量证据**：

```powershell
(Invoke-RestMethod "http://sop-18:9200/rag_keyword_store/_count").count
```

预期是 `0` 或很小。然后选一种方式补：

**方式 A（推荐先试）**：对每篇重新触发分块，让流水线重跑一遍（含写 ES）

```powershell
$base = "http://localhost:9090/api/ragent"
$t = (Invoke-RestMethod "$base/auth/login" -Method Post -Body (@{username='admin';password='admin'} | ConvertTo-Json) -ContentType 'application/json').data.token
$h = @{ Authorization = $t }
$kb = "2127782030363197440"   # learn_demo
$docs = (Invoke-RestMethod "$base/knowledge-base/$kb/docs?page.current=1&page.size=200" -Headers $h).data.records
foreach ($d in $docs) {
  $r = Invoke-RestMethod "$base/knowledge-base/docs/$($d.id)/chunk" -Method Post -Headers $h
  "{0} -> {1} {2}" -f $d.docName, $r.code, $r.message
  Start-Sleep -Milliseconds 800
}
```

**先只跑 3 篇**，确认 ES `_count` 涨了再跑全量。
**如果接口拒绝**（例如提示状态不允许重跑）：去读 `KnowledgeDocumentServiceImpl.startChunk` 的前置判断，
把拒绝条件找出来——这是本任务要求你自己定位的第一个代码问题。

**方式 B（兜底）**：`new` 一个空库（`learn_demo2`），用 `scripts/ingest-folder.ps1` 重新灌一遍。
代价是重复 51 篇的 embedding 费用（很小），好处是干净。

**验收**：ES `_count` ≈ 194（与 chunk 总数一致）。

---

## 4. 跑三组对照

每组跑完把 `summary` 抄进第 5 步的表。**每组之间只改一个开关**。

```powershell
# A 已经跑过（20261202-223931），不用重跑；想复跑用：
python scripts/eval_retrieval.py --tag A-vector-only

# B：只开关键词（重启时加 --rag.search.channels.vector.enabled=false）
python scripts/eval_retrieval.py --tag B-keyword-standard

# C：两路都开 + RRF 融合（重启时两个通道都 true）
python scripts/eval_retrieval.py --tag C-fusion-standard
```

> `--tag` 会出现在 `evals/runs/<时间>_<tag>.json` 文件名里，别写错，否则三组混在一起没法比。

---

## 5. 记录表（你填，填完发我）

| 指标 | A 仅向量 | B 仅关键词 | C 融合 | 你的解读 |
|---|---|---|---|---|
| doc_recall@10 | 1.000 | | | |
| chunk_precision@10 | 0.496 | | | |
| MRR | 0.918 | | | |
| nDCG@10 | 0.895 | | | |
| p50 延迟 | 1918 ms | | | |
| p95 延迟 | 2790 ms | | | |
| 负样本误召率 | 1.000 | | | |

另外记录两个观察（比数字更重要）：

- [ ] B 组有没有出现"文档召回率掉得厉害但 MRR 还行"的情况？为什么？
- [ ] 日志里 `ChannelAttribution` 那一行怎么写的？融合后每条证据能看出它来自哪个通道吗？
  搜日志：`Select-String -Path .output\backend.log -Pattern "通道|ChannelAttribution" | Select-Object -Last 5`

---

## 6. 做完要能回答（学习验收，答不上就等于没做）

1. 为什么"只开 keyword 不开 vector"这一组，召回率可能比不过 A？关键词通道的短板具体是什么？
2. C 组比 A 组好或差，能不能归因到"关键词补上了向量漏掉的那几条"？去 `evals/runs/` 里对比 C 和 A 的**逐条 chunk 命中**，找出至少 2 条"只有关键词能召回"的问题。
3. 如果现在装上了 IK，你会预期哪几个指标变化最大？为什么（提示：看第 2.2 步 standard 切出来的单字有多碎）。

---

## 7. 已知的坑（省你时间）

- **改 `application.yaml` 必须重新打包**才生效；命令行 `--key=value` 覆盖不需要打包。
- **命令行长参数用 ASCII**，别在参数里带中文，会被控制台代码页破坏。
- **`.ps1` 脚本必须存成 UTF-8 with BOM**，否则中文语法报错（这是本项目踩过的坑）。
- 后端每次重启后，第一次请求会触发模型健康检查/熔断状态重置，**先打一发热身请求**再开始跑评测。
- `qwen3-max` 在百炼上返回 404，会触发一次 fallback 重试，日志里看到 `Chat model failed, fallback to next` 是已知现象，不是你的配置错了。
