# 阶段 0：建立观察能力

> 目标：**在一次问答里能说清"发生了什么"**。这一阶段不追求效果好坏，只追求"看得见"。
>
> 为什么先做这个：后面每个阶段都要判断"改了之后是变好还是变差"。没有观察能力，
> 你只能凭感觉；有了它，你能指着某个节点说"这里漏了 3 条""这里多花了 800ms"。
>
> 本阶段**不碰任何检索参数**。开通道、调 k、开关 rerank 都是阶段 2 之后的事。

前置状态（已由环境准备完成）：
- 后端 9090 运行中、前端 5173 运行中、登录 `admin` / `admin`
- 数据库业务表已清空，知识库列表为空（`total = 0`）
- 向量维度 1024（`text-embedding-v3`），ES 无 IK，图谱未部署

---

## 第 1 步：灌入唯一一篇文档

数据库是空的，先要有东西可检索。

```powershell
cd "F:\Project Repository\ragent"
.\scripts\ingest-one-doc.ps1 `
  -FilePath "data\help-center\product\产品数据管理\研发物料.md" `
  -KbName "learn-demo" `
  -CollectionName "learn_demo"
```

**应该看到**：`上传成功` → `pending → running` → `success`，末尾打印 `chunk 数 ≈ 10`，
并自动做一次检索自检打印召回条数。

### 核对硬指标

```bash
ssh sop-18 "docker exec -i ragent-postgres psql -U postgres -d ragent -c \"select (select count(*) from t_knowledge_base) kb, (select count(*) from t_knowledge_document) docs, (select count(*) from t_knowledge_chunk) chunks, (select count(*) from t_knowledge_vector) vectors;\""
```

**必须满足**：`kb=1`、`docs=1`、`vectors = chunks`。

> `chunks ≠ vectors` 是本项目最容易踩的静默故障：chunk 写进了关系库但没进向量库，
> 检索时不会报错，只是召回为空。之前「帮助中心」库就栽在这里（168 chunk / 0 向量）。

---

## 第 2 步：提四个问题，观察答案与来源

打开 **http://127.0.0.1:5173**，用 `admin` / `admin` 登录，进入问答页（`/chat`）。

按顺序问下面四个，**每个问题都记录**：回答内容、答案末尾的来源面板引用了哪些文档/chunk。

| # | 问题 | 想观察什么 |
|---|---|---|
| Q1 | 研发物料类型是什么 | 文档里有明确定义（"重要概念"一节）→ 看能不能精确命中那一节 |
| Q2 | 物料创建发布流程是怎样的 | 文档里有分步骤流程 → 看召回的是整段流程还是碎片 |
| Q3 | 研发物料有哪些字段 | 文档末尾是大表格 → 看表格能否被完整召回（表格是分块的难点） |
| Q4 | 这个系统的发票怎么开 | **文档里没有** → 看它会硬答、还是说不知道 |

> Q4 是故意设计的。之前评测里发现「负样本误召率 100%」——链路没有相关性阈值，
> 什么都敢召回喂给模型。这一问先用眼睛确认现象，修不修是后面的事。

---

## 第 3 步：打开链路追踪，逐节点读一次

访问 **http://127.0.0.1:5173/admin/traces**，找到刚才 Q2 对应的那条 trace（按时间倒序，最新在上），
点进详情页 `/admin/traces/{traceId}`。

沿着节点顺序读，把每一步的输入输出记下来。**重点回答这五个问题**：

| # | 要回答的问题 | 数据在哪 |
|---|---|---|
| A1 | 改写后的 query 是什么？被拆成了几个子问题？ | 改写节点（`Rewrite`/`rewrite`） |
| A2 | 意图识别命中了哪个节点？置信度多少？ | 意图节点（`Intent`），看 `intentLeafIds` 是否为空 |
| A3 | 召回了几条 chunk？实际进 LLM 的是几条？ | 检索节点 + 融合/Rerank 节点 |
| A4 | 各通道各贡献了几条？融合后谁存活？ | 通道归因日志（`ChannelAttribution`，见后端日志） |
| A5 | 整条链路耗时多少？哪一段最慢？ | trace 详情里的耗时字段 |

### 后端日志里对应的关键字

在运行后端的终端里搜这几行（它们比 trace 页面更细）：

```
Query 改写        →  改写后的 query
意图               →  intentLeafIds / 置信度
多通道检索         →  各通道召回条数
RRF 融合           →  通道数、k、融合后条数
后置处理器 Rerank  →  输入 N 个 Chunk, 输出 M 个 Chunk
```

---

## 第 4 步：填这张表（填完发我，我写进 progress-log）

| 项 | Q1 | Q2 | Q3 | Q4 |
|---|---|---|---|---|
| 改写后 query | | | | |
| 子问题数 | | | | |
| 命中意图 | | | | |
| 召回 chunk 数 | | | | |
| 进 LLM 条数 | | | | |
| 各通道贡献 | | | | |
| 总耗时 ms | | | | |
| 答案对了吗 | | | | |
| 来源面板引用了谁 | | | | |

---

## 第 5 步：读一个类（本阶段唯一要求读的代码）

`bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java`

带着问题读：**一次请求从进来到吐出第一个字，中间经过了哪些步骤？**

读完能画出来就行，不需要记住类名。对照你在第 3 步看到的 trace 节点，确认一一对上。

---

## 验收标准

- [ ] `vectors = chunks`，文档状态 `success`
- [ ] 四个问题都问过，来源面板都看过
- [ ] 能在 `/admin/traces` 里找到并读懂一条 trace
- [ ] 五个观察问题（A1~A5）都能答上来
- [ ] 能说出一次问答经过哪几个阶段

---

## 卡住时往哪看

| 现象 | 先看哪里 |
|---|---|
| 上传就失败 | 后端日志搜 `upload`，常见是 `处理模式不能为空`（漏 `processMode`）或存储连不上 |
| 状态一直 pending | MQ 没消费：日志搜 `文档分块 - 事务消息发送结果`，确认 `SEND_OK` |
| 变 failed | 日志搜 `文档分块任务执行失败`，往下看 `Caused by` |
| 问答无召回 | 先对 `chunks == vectors`，再确认知识库的 `collection_name` 与配置一致 |
| trace 页面空白 | 确认 `rag.trace.enabled: true`，且真的发起过提问（trace 是提问时才写） |
| 答案在胡编 | 正常，这一阶段就是要把"没有阈值"这个现象看清楚，不要急着修 |

---

## 本阶段明确不做的事

- 不改 `application.yaml` 任何开关
- 不调 `rrf-k` / `top-k` / `rerank-candidate-limit`
- 不碰 ES、LightRAG
- 不做评测分数对比（单篇语料下 recall 恒为 1.0，没有对比意义）
