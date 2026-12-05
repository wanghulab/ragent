# 阶段 0 重置：清空业务数据，从单篇文档重新开始

> 目的：把当前"188 篇文档 / 64 成功 / 123 积压 / 1 失败"的混乱状态清掉，
> 回到干净起点，只用一篇推荐文档重走一遍学习计划的阶段 1。
>
> 前置认知：**清库只是抹掉数据，不是修复问题**。B1/B2/B5 已修复，清完后的重启与入库
> 必须能一次成功；若再次失败，说明还有未发现的阻塞，不要靠反复清库掩盖。

---

## 一、当前影响面（清空前的实测数字）

| 表 | 行数 | 处理 |
|---|---|---|
| `t_knowledge_chunk` | 365 | 清空 |
| `t_knowledge_vector` | 196 | 清空 |
| `t_knowledge_document` | 188（64 成功 / 123 积压 / 1 失败） | 清空 |
| `t_knowledge_base` | 4 | 清空 |
| `t_knowledge_document_chunk_log` | 79 | 清空 |
| `t_rag_trace_node` / `t_rag_trace_run` | 160 / 12 | 清空 |
| `t_ingestion_task` / `t_ingestion_task_node` | 48 / 144 | 清空 |
| `t_message` / `t_conversation` | 24 / 5 | 清空 |
| `t_biz_change_log` | 424 | 清空 |
| `t_knowledge_vector_bak1536` | 105 | **保留**（旧 1536 维向量备份，阶段 6 定稿维度后再决定去留） |
| `t_user` | 1 | **保留**（admin） |
| `t_intent_node` | 3 | **保留**（意图树） |
| `t_agent_profile` / `t_agent_prompt` | 1 / 6 | **保留**（内置人设提示词） |
| `t_ingestion_pipeline` / `t_ingestion_pipeline_node` | 1 / 6 | **保留**（pipeline 定义） |

数据库无外键约束（`fk_count = 0`），所以清理顺序不敏感。

---

## 二、步骤（全部在 sop-18 上执行，或从本机 `ssh sop-18` 进去）

### 第 1 步：确认后端已停止

清库期间**必须保持后端停止**，否则 RocketMQ 消费者和定时任务可能把旧记录重新处理。

```bash
# 本机检查
Test-NetConnection localhost -Port 9090     # 应为 False
```

### 第 2 步：先备份，再删除

```bash
ssh sop-18

mkdir -p /opt/ragent/backup
docker exec ragent-postgres pg_dump -U postgres -d ragent \
  -t t_knowledge_base -t t_knowledge_document -t t_knowledge_chunk -t t_knowledge_vector \
  > /opt/ragent/backup/20261203-before-reset.sql

ls -lh /opt/ragent/backup/        # 确认文件非空（预计几百 KB ~ MB）
```

### 第 3 步：清空业务表

```bash
docker exec -i ragent-postgres psql -U postgres -d ragent <<'SQL'
BEGIN;
TRUNCATE TABLE
  t_knowledge_vector,
  t_knowledge_chunk,
  t_knowledge_document,
  t_knowledge_document_chunk_log,
  t_knowledge_base,
  t_ingestion_task_node,
  t_ingestion_task,
  t_rag_trace_node,
  t_rag_trace_run,
  t_message,
  t_conversation,
  t_biz_change_log,
  t_message_feedback,
  t_sample_question,
  t_query_term_mapping
RESTART IDENTITY CASCADE;
COMMIT;
SQL
```

### 第 4 步：验证清空结果

```bash
docker exec -i ragent-postgres psql -U postgres -d ragent -c "
select 'chunk' t, count(*) from t_knowledge_chunk
union all select 'vector', count(*) from t_knowledge_vector
union all select 'document', count(*) from t_knowledge_document
union all select 'kb', count(*) from t_knowledge_base
union all select 'user(保留)', count(*) from t_user
union all select 'intent(保留)', count(*) from t_intent_node
union all select 'bak1536(保留)', count(*) from t_knowledge_vector_bak1536;"
```

**期望**：前 4 项全为 `0`；`user=1`、`intent=3`、`bak1536=105`。

### 第 5 步：清理对象存储里的孤儿文件（推荐做，非必须）

数据库删了，但 MinIO 里 `ragent-sources` 桶下还留着所有上传过的原文件。不清也能跑，
只是桶里会堆着没有记录指向的垃圾；清了对后续排查更干净。

打开 MinIO 控制台 **http://sop-18:9003**（账号 `rustfsadmin` / `rustfsadmin`）：

- 桶 `ragent-sources`：删除除桶本身以外的所有前缀（`learn_demo/`、`rag_default_store/` 等）
- 桶 `ragent-assets`：同样清空（PDF 抽图产物）

### 第 6 步：确认 ES 无需清理

当前 ES 只有别人的 `sop-analyzer-vector`，项目索引 `rag_keyword_store` **尚未创建**，无需处理。

若之前已创建过，则执行：

```bash
curl -X DELETE "http://sop-18:9200/rag_keyword_store"
```

⚠️ 只删 `rag_keyword_store`，**不要动 `sop-analyzer-vector`**（不是本项目的数据）。

### 第 7 步：确认 Redis 无残留信号量

后端正常停止时会释放上传/MinerU 信号量；若异常退出可能残留，导致再次上传一直被限流。

```bash
ssh sop-18 "docker exec sop-redis redis-cli -a 123456 --no-auth-warning keys 'rag:*'"
```

有残留再删（`rag:document:upload`、`rag:mineru:parse`）：

```bash
ssh sop-18 "docker exec sop-redis redis-cli -a 123456 --no-auth-warning del rag:document:upload rag:mineru:parse"
```

---

## 三、从 0 开始重走阶段 1

### 第 8 步：启动后端与前端

```powershell
cd "F:\Project Repository\ragent"
.\mvnw.cmd -pl bootstrap spring-boot:run          # 终端 1

cd "F:\Project Repository\ragent\frontend"
npm run dev                                        # 终端 2
```

启动成功的三个标志：
- `Started RagentApplication in ...`
- `chat 档位配置校验通过: tiers=[standard, deep, fast]`
- `对象存储桶就绪 bucket=ragent-sources`

### 第 9 步：灌入唯一一篇推荐文档

```powershell
cd "F:\Project Repository\ragent"
.\scripts\ingest-one-doc.ps1 `
  -FilePath "data\help-center\product\产品数据管理\研发物料.md" `
  -KbName "learn-demo" `
  -CollectionName "learn_demo"
```

**期望产出**（脚本末尾会自己打印）：文档状态 `success`、`chunk 数 ≈ 10`、检索自检能召回该文档。

### 第 10 步：核对四个数字

```bash
ssh sop-18 "docker exec -i ragent-postgres psql -U postgres -d ragent -c \"
select (select count(*) from t_knowledge_base) kb,
       (select count(*) from t_knowledge_document) docs,
       (select count(*) from t_knowledge_chunk) chunks,
       (select count(*) from t_knowledge_vector) vectors;\""
```

**期望**：`kb=1`、`docs=1`、`chunks≈10`、`vectors=chunks`（chunk 数与向量数必须相等，
不相等说明有 chunk 没写进向量库——这正是之前 `rag_default_store` 踩过的坑）。

### 第 11 步：跑第一份干净基线

```powershell
cd "F:\Project Repository\ragent"
python scripts/eval_retrieval.py --tag stage0-single-doc
```

把输出的 `doc_recall@10 / chunk_precision@10 / MRR / nDCG@10 / p50 / p95` 填进 `docs/progress-log.md` 新条目。

> 注意：单篇语料下的 recall 一定是 1.0，这一轮的意义不是"分数高"，而是**确认链路每个数字都对得上**
> （文档数、chunk 数、向量数、召回条数）。真正的对比从阶段 2 才成立。

---

## 四、完成标准

- [ ] 备份文件已生成且非空
- [ ] 第 4 步验证：业务表全 0，保留表数字不变
- [ ] 第 9 步：单篇文档一次成功，无 embedding / MQ 报错
- [ ] 第 10 步：`chunks == vectors`
- [ ] 第 11 步：`evals/runs/*stage0-single-doc*.json` 已生成
- [ ] `docs/progress-log.md` 已追加本轮条目（含四块）

---

## 五、回滚

```bash
ssh sop-18
docker exec -i ragent-postgres psql -U postgres -d ragent < /opt/ragent/backup/20261203-before-reset.sql
```

只能恢复这 4 张表的**行数据**；`t_knowledge_vector` 的 `vector` 类型需要 pgvector 扩展在位（已装）。
其余表（trace / message / biz_change_log）没备份，属可接受损失。

---

## 六、为什么删掉的是这些、留下的是那些

判断依据只有一条：**删掉的都是"跑出来的数据"，留下的是"配置和身份"**。

- 知识库 / 文档 / chunk / 向量：学习过程产物，随时可重建 → 删
- trace / 任务 / 对话 / 变更日志：运行痕迹，清掉避免干扰观察 → 删
- user / intent / agent 人设 / pipeline：系统初始化数据，删了要重新导 init_data → 留
- bak1536：唯一一份旧维度向量，维度决策未定稿前不能丢 → 留
