# 文档去重与 chunk 增量更新 设计文档

- **日期**：2026-08-13
- **范围**：本轮 brainstorm 仅覆盖「需求 3：双层 hash 去重」；需求 1（批量上传）与需求 2（图床链接处理）后续单独立项
- **状态**：待用户审阅 → 通过后转 writing-plans 制定实施计划

---

## 1 背景与现状

### 1.1 现状速览

| 项 | 现状 | 文件位置 |
|---|---|---|
| 上传链路 | 单文件 `MultipartFile`，落 RustFS 后写 `t_knowledge_document`，状态 `pending`；ingestion 由用户手动「开始分块」触发 | `KnowledgeDocumentController.java:85`、`KnowledgeDocumentServiceImpl.java:144` |
| 文档实体 | `KnowledgeDocumentDO` 无 `documentHash` 字段；DB 列 `t_knowledge_document.document_hash` 由 `upgrade_v1.5_to_v1.6.sql` 新增，**但实体类未补**，业务代码零对接 | `KnowledgeDocumentDO.java`、`schema_pg.sql:178`、`upgrade_v1.5_to_v1.6.sql` |
| chunk hash | `t_knowledge_chunk.content_hash VARCHAR(64)` 已存在；`KnowledgeChunkServiceImpl` 写入时 `SecureUtil.sha256(content)` 计算，**但从不查询**——纯粹留痕 | `KnowledgeChunkServiceImpl.java:131,221,285` |
| chunk 持久化 | `persistChunksAndVectorsAtomically` 单事务：`deleteByDocId` + `batchCreate` + 向量库 `deleteDocumentVectors` + `indexDocumentChunks`——**先全删后全插**，无增量 | `KnowledgeDocumentServiceImpl.java:295` |
| hash 工具 | 项目内 SHA-256 计算散落 3 处实现（Hutool `SecureUtil.sha256`、Hutool `DigestUtil.sha256Hex`、JDK `MessageDigest`），无统一工具类 | `KnowledgeChunkServiceImpl.java`、`DeduplicationPostProcessor.java`、`RemoteFileFetcher.java` |
| 向量库 | PG 后端 `t_knowledge_vector.id` 与 `t_knowledge_chunk.id` 共享主键（1:1），`PgVectorStoreService` 用 `ON CONFLICT (id) DO UPDATE`；Milvus 后端由 `VectorSpaceInitializer` 初始化共享 collection | `PgVectorStoreService.java`、`VectorSpaceInitializer.java` |
| DB 迁移机制 | 无 Flyway/Liquibase，手工 psql 执行 `upgrade_vX.X_to_vX.X.sql`；`schema_pg.sql` 是全量脚本 | `resources/database/` |

### 1.2 核心问题

- **同一份文件可被重复上传**到同一知识库，浪费存储 + 重复入库 + chunk 重复
- **文档修订后重新分块**走「全删全插」路径，所有 chunk 的 embedding 被重算，浪费 LLM 调用成本（embedding 是按 token 计费）
- chunk 级 hash 写入却不查询，是「半成品」

### 1.3 目标

| 目标 | 衡量标准 |
|---|---|
| 文档级去重 | 同 KB 内同字节 SHA-256 的文件不允许二次入库，返回已存在 doc_id |
| chunk 级增量 | 文档修订后，仅内容变化的 chunk 重算 embedding；未变 chunk 的向量被复用 |
| 向量库一致性 | PG chunk 与向量库元数据保持一致（chunk_index 等不漂移） |
| 代码整理 | 统一 SHA-256 工具类，迁移散落实现 |

### 1.4 非目标

- 跨知识库去重（明确排除，未来如有需要可基于全局 hash 表扩展）
- 文档修订版本历史（保留 chunk 软删除与历史快照）
- 规范化 hash（BOM 去除、换行统一、metadata 剥离）——YAGNI，字节级足够
- 自动检测外部存储中已存在文件并复用（仅 KB 内 DB 层去重）

---

## 2 核心决策

| 决策 | 选择 | 理由 |
|---|---|---|
| 文件去重范围 | **知识库内**（`(kb_id, document_hash)` 唯一） | 同文件可入不同 KB（不同业务场景需要同一份参考） |
| 重复文件行为 | **静默跳过**，返回已存在 doc_id | 不打断批量上传流程；前端 toast 区分 |
| `document_hash` 算法 | 字节级 SHA-256（Hutool `SecureUtil.sha256`） | 与 chunk hash 统一；YAGNI 规范化 |
| `document_hash` 计算位置 | `KnowledgeDocumentServiceImpl.upload` 中、存 RustFS 之前 | 最省存储与带宽 |
| chunk 增量策略 | **hash 集合 diff + 复用 vector** | 简单；最大化复用 |
| chunk 删除处理 | **硬删除** | 与现有 `deleteByDocId` 一致；查询性能最佳 |
| chunk_id 复用 | 同 hash 复用旧 id，PG update `chunk_index`，向量库 update metadata | 向量库行不需要 delete+insert，仅 update metadata；性能最佳 |
| 并发保护 | DB 唯一约束 `(kb_id, document_hash)` + service 层 catch `DuplicateKeyException` 回收孤儿 RustFS 对象 | 双保险 |

---

## 3 数据模型变更

### 3.1 Java 实体

`KnowledgeDocumentDO` 新增字段：

```java
/** 文件字节 SHA-256，用于上传去重；存量数据为 NULL */
private String documentHash;
```

### 3.2 DB 迁移（新建 `upgrade_v1.6_to_v1.7.sql`）

```sql
-- 文档去重：知识库内 (kb_id, document_hash) 唯一索引（并发兜底）
-- document_hash 列已由 upgrade_v1.5_to_v1.6.sql 创建，这里仅加索引
-- 用唯一索引（非约束）的原因：PG 的 ADD CONSTRAINT 不支持 IF NOT EXISTS，
-- 而唯一索引可 CREATE UNIQUE INDEX IF NOT EXISTS 实现幂等（与 v1.6 脚本风格一致）
CREATE UNIQUE INDEX IF NOT EXISTS uk_kb_doc_hash
  ON t_knowledge_document (kb_id, document_hash);

COMMENT ON COLUMN t_knowledge_document.document_hash IS '文件字节 SHA-256，KB 内去重键';
```

> **NULL 语义**：Postgres 唯一索引自动忽略全 NULL 行，存量数据（`document_hash IS NULL`）不受影响，多行 NULL 不会冲突；只有当至少一列为非 NULL 时才参与唯一性判定——本场景 `kb_id` 永远非空，`document_hash` 允许 NULL，存量数据安全。
>
> **`schema_pg.sql` 同步**：在 `t_knowledge_document` 全量建表语句里补 `document_hash VARCHAR(64)` 列，并在表后追加 `CREATE UNIQUE INDEX uk_kb_doc_hash ON t_knowledge_document (kb_id, document_hash);`，保证新部署也包含。

### 3.3 不需要变更的部分

- `t_knowledge_chunk.content_hash`：列与索引已就位（v1.6 已加 `idx_chunk_content_hash`）
- `t_knowledge_vector`：PG schema 不动（id 与 chunk 共享主键）；Milvus collection schema 不动

---

## 4 上传链路改造

### 4.1 `KnowledgeDocumentServiceImpl.upload` 流程

```java
public KnowledgeDocumentVO upload(String kbId, MultipartFile file, KnowledgeDocumentUploadRequest req) {
    // 1. 计算 document_hash（字节级 SHA-256）
    String documentHash = ContentHashUtils.sha256Hex(file.getBytes());

    // 2. 查重（KB 内）
    KnowledgeDocumentDO existing = documentMapper.selectByKbAndHash(kbId, documentHash);
    if (existing != null) {
        return toVO(existing).deduplicated(true).deduplicatedFromDocId(existing.getId());
    }

    // 3. 文件本体上传 RustFS（仅新文件）
    StoredFileDTO stored = fileStorageService.upload(namespace, file);

    // 4. 构造 DO 并落库（document_hash 写入）
    KnowledgeDocumentDO doc = KnowledgeDocumentDO.builder()
            .kbId(kbId)
            .docName(req.getDocName())
            .fileUrl(stored.getKey())
            .fileType(resolveType(file))
            .fileSize(file.getSize())
            .documentHash(documentHash)
            .status(DocumentStatus.PENDING.getCode())
            ... // 其他字段
            .build();

    try {
        documentMapper.insert(doc);
    } catch (DuplicateKeyException e) {
        // 5. 并发兜底：唯一索引冲突 → 回收孤儿 RustFS 对象 + 返回已存在
        fileStorageService.deleteByUrl(stored.getKey());
        KnowledgeDocumentDO racer = documentMapper.selectByKbAndHash(kbId, documentHash);
        log.info("上传并发去重命中 - kbId:{}, hash:{}, existingDocId:{}", kbId, documentHash, racer.getId());
        return toVO(racer).deduplicated(true).deduplicatedFromDocId(racer.getId());
    }

    return toVO(doc).deduplicated(false);
}
```

### 4.2 Mapper 新增方法

`KnowledgeDocumentMapper`（用 wrapper 实现，加 `deleted=0` 过滤）：

```java
@Select("SELECT * FROM t_knowledge_document WHERE kb_id = #{kbId} AND document_hash = #{hash} AND deleted = 0 LIMIT 1")
KnowledgeDocumentDO selectByKbAndHash(@Param("kbId") String kbId, @Param("hash") String documentHash);
```

### 4.3 `KnowledgeDocumentVO` 字段扩展

```java
private boolean deduplicated;             // true 表示本次被去重跳过
private String deduplicatedFromDocId;     // 被复用的原 doc_id（自映射时等于 id）
```

前端 `uploadDocument` 调用方检查 `deduplicated`，true 时显示「文件已存在，已跳过」而非错误。

---

## 5 chunk 增量持久化（核心）

### 5.0 关键设计约束：doc-scoped + 同 doc 内 hash 重复支持

- **Doc-scoped**：算法只针对当前 `docId` 操作。`listByDocId(docId)` 只返回当前文档的 chunks，**其他文档的相同 hash chunk 完全不参与**——修改文档 A 不会影响文档 B 的相同内容 chunk（PG 与向量库的 `doc_id` 字段保证隔离）。
- **同 doc 内 hash 重复支持**：同一文档不同章节出现相同 chunk 是合理的（如模板套话、重复段落）。算法用 **Multimap + FIFO** 复用——同 hash 的旧 chunk 全部入队，新 chunk 按出现顺序 pop 一个复用。这样修改其中一个章节的 chunk 时，对应 hash 不命中走新增；未变的同 hash chunk 按 FIFO 顺序被复用，不会被误删。

### 5.1 替换 `persistChunksAndVectorsAtomically` 为 `persistChunksIncrementally`

```java
private int persistChunksIncrementally(String collectionName, String docId, List<VectorChunk> newChunks) {
    return transactionOperations.execute(status -> {
        // 1. 加载旧 chunks（PG，仅当前 doc），按 content_hash 索引为 FIFO 队列
        //    doc-scoped：listByDocId 只返回 docId 的 chunks，跨文档 hash 重复天然隔离
        List<KnowledgeChunkDO> oldChunks = chunkService.listByDocId(docId);
        Map<String, ArrayDeque<KnowledgeChunkDO>> oldByHash = new HashMap<>();
        for (KnowledgeChunkDO old : oldChunks) {
            oldByHash.computeIfAbsent(old.getContentHash(), k -> new ArrayDeque<>()).addLast(old);
        }
        Set<String> oldIds = oldChunks.stream().map(KnowledgeChunkDO::getId).collect(toSet());

        // 2. 分类：复用 / 新增
        //    reuseMap 用 chunk_id 作 key（而非 hash），避免同 doc 内多个相同 hash chunk 互相覆盖
        Map<String, KnowledgeChunkDO> reuseMap = new HashMap<>();   // oldChunkId → oldChunk
        Map<Integer, String> indexToOldId = new HashMap<>();        // 新 chunkIndex → 复用的 oldId
        Map<Integer, String> indexToHash = new HashMap<>();         // 新 chunkIndex → hash
        List<VectorChunk> toEmbed = new ArrayList<>();              // 仅新增的需要算 embedding

        for (int i = 0; i < newChunks.size(); i++) {
            VectorChunk c = newChunks.get(i);
            String hash = ContentHashUtils.sha256Hex(c.getContent());
            indexToHash.put(i, hash);

            ArrayDeque<KnowledgeChunkDO> candidates = oldByHash.get(hash);
            if (candidates != null && !candidates.isEmpty()) {
                // FIFO：按出现顺序 pop 一个复用（同 hash 多个旧 chunk 时不会丢内容）
                KnowledgeChunkDO reused = candidates.pollFirst();
                reuseMap.put(reused.getId(), reused);
                indexToOldId.put(i, reused.getId());
            } else {
                // 新增
                if (StrUtil.isBlank(c.getChunkId())) {
                    c.setChunkId(IdUtil.getSnowflakeNextIdStr());
                }
                toEmbed.add(c);
            }
        }

        // 3. 待删除 = 旧 ids − 被 pop 复用的 ids
        //    队列里未被 pop 的旧 chunk（同 hash 多余的）也在此被清除
        Set<String> reuseIds = reuseMap.keySet();
        List<String> toDeleteIds = oldIds.stream()
                .filter(id -> !reuseIds.contains(id))
                .collect(Collectors.toList());

        // 4. 仅对新增 chunk 算 embedding（关键省调用）
        if (!toEmbed.isEmpty()) {
            chunkEmbeddingService.embed(toEmbed, null);
        }

        // 5a. 删除（PG + 向量库）
        if (!toDeleteIds.isEmpty()) {
            chunkService.deleteByIds(toDeleteIds);
            vectorStoreService.deleteChunksByIds(collectionName, toDeleteIds);
        }
        // 5b. 插入（PG + 向量库）
        if (!toEmbed.isEmpty()) {
            List<KnowledgeChunkCreateRequest> newChunkReqs = toEmbed.stream()
                    .map(vc -> {
                        KnowledgeChunkCreateRequest req = new KnowledgeChunkCreateRequest();
                        req.setChunkId(vc.getChunkId());
                        req.setContent(vc.getContent());
                        return req;
                    }).collect(Collectors.toList());
            chunkService.batchCreate(docId, newChunkReqs);
            vectorStoreService.indexChunks(collectionName, toEmbed);
        }
        // 5c. 更新 metadata（复用 chunk 的 chunk_index 若漂移则更新）
        List<KnowledgeChunkDO> toUpdateMeta = new ArrayList<>();
        for (int i = 0; i < newChunks.size(); i++) {
            String oldId = indexToOldId.get(i);
            if (oldId == null) continue;  // 新增 chunk 跳过
            KnowledgeChunkDO reused = reuseMap.get(oldId);
            if (!Integer.valueOf(i).equals(reused.getChunkIndex())) {
                reused.setChunkIndex(i);
                toUpdateMeta.add(reused);
            }
        }
        if (!toUpdateMeta.isEmpty()) {
            chunkService.batchUpdateChunkIndex(toUpdateMeta);
            vectorStoreService.updateChunksMetadata(collectionName, toUpdateMeta);
        }

        // 6. 更新 doc.chunkCount + status=success
        documentMapper.update(null, new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                .set(KnowledgeDocumentDO::getChunkCount, newChunks.size())
                .set(KnowledgeDocumentDO::getStatus, DocumentStatus.SUCCESS.getCode())
                .eq(KnowledgeDocumentDO::getId, docId));

        return newChunks.size();
    });
}
```

### 5.1.1 同 doc 内 hash 重复场景验证

| 场景 | 旧 chunks | 新 chunks | 算法行为 | 结果 |
|---|---|---|---|---|
| 两个相同 chunk 都不改 | `[X@0(id=A), X@1(id=B)]` | `[X, X]` | i=0 pop id=A 复用；i=1 pop id=B 复用；toDelete 空 | id=A、id=B 都保留 ✅ |
| 改第一个 | `[X@0(A), X@1(B)]` | `[X', X]` | i=0 hash(X') 未命中 → 新增 C；i=1 pop id=A 复用（idx 1→1 无 update）；toDelete={B} | id=A 保留(hash=X)，id=C 新(hash=X')，id=B 删 ✅ |
| 改第二个 | `[X@0(A), X@1(B)]` | `[X, X']` | i=0 pop id=A 复用；i=1 hash(X') 未命中 → 新增 C；toDelete={B} | id=A 保留，id=C 新 ✅ |
| 删一个 | `[X@0(A), X@1(B)]` | `[X]` | i=0 pop id=A 复用；toDelete={B} | id=A 保留，id=B 删 ✅ |

**chunk_id 对调说明**：修改同 hash 的某个 chunk 时，"哪个旧 chunk 被复用"由 FIFO 决定——文档最终**内容、位置、向量库 metadata 都正确**，但 chunk_id 可能"对调"（id=A 可能对应原 id=B 的章节位置）。对 RAG 检索无影响（检索只关心 content + embedding + metadata.doc_id），chunk_id 仅是向量库主键。

### 5.2 边界场景

| 场景 | 行为 |
|---|---|
| 文档一字未改重新触发分块 | 所有 chunk hash 命中 → `toEmbed` / `toInsert` / `toDeleteIds` / `toUpdateMeta` 全空，仅 status=success + chunkCount 不变 |
| 完全不同文件覆盖 | `reuseMap` 空、`toInsert` 全部、`toDeleteIds` 全部旧 → 退化为「全删全插」（语义一致，路径不同） |
| 中间插入一段内容 | 新 chunk 走 insert + embed；后续未变 chunk 因 hash 命中复用，仅 `chunk_index` 漂移 → 走 update metadata |
| 修改某 chunk 文本 | 该 chunk hash 不命中 → insert + embed；旧对应 chunk 走 delete（hash 集合差集） |
| **同 doc 内 hash 重复**（两个章节相同段落） | Multimap FIFO 队列保留所有同 hash 旧 chunk，新 chunk 按顺序 pop 复用；不会因 `toMap` 第三参数丢内容 |
| **跨 doc 相同 hash**（不同文档有相同 chunk） | doc-scoped：`listByDocId(docId)` 只返回当前 doc，跨 doc 的 chunk 完全不参与 diff，互不影响 |

### 5.3 `VectorStoreService` 接口扩展

| 新增方法 | PG 实现 | Milvus 实现 |
|---|---|---|
| `deleteChunksByIds(collectionName, List<String> ids)` | `DELETE FROM t_knowledge_vector WHERE id IN (...)` | `delete(byIdsFilter)` |
| `indexChunks(collectionName, List<VectorChunk> chunks)` | 批量 INSERT（从现有 `indexDocumentChunks` 拆出批量 insert 部分） | 批量 insert |
| `updateChunksMetadata(collectionName, List<KnowledgeChunkDO> chunks)` | `UPDATE t_knowledge_vector SET metadata=? WHERE id=?`（仅 chunk_index 等变化） | `upsert`（id 不变，metadata 字段 update） |

> **保留**：现有 `indexDocumentChunks(collectionName, docId, chunks)` 改造成「先 delete-by-doc 再 indexChunks」的便捷组合（手动触发全量重建入口），内部复用上面三个新方法。

---

## 6 工具类整理

### 6.1 新建 `framework/src/.../util/ContentHashUtils.java`

```java
public final class ContentHashUtils {
    private ContentHashUtils() {}

    /** 文件字节级 SHA-256 → 64 字符 hex */
    public static String sha256Hex(byte[] bytes) {
        return SecureUtil.sha256(bytes);
    }

    /** 文本 SHA-256 → 64 字符 hex（UTF-8） */
    public static String sha256Hex(String text) {
        return SecureUtil.sha256(text);
    }
}
```

### 6.2 迁移散落调用点

| 文件 | 现实现 | 迁移后 |
|---|---|---|
| `KnowledgeChunkServiceImpl.java:131,221,285` | `SecureUtil.sha256(content)` | `ContentHashUtils.sha256Hex(content)` |
| `DeduplicationPostProcessor.java:80-82` 与 `ChannelAttribution.java:52` | `DigestUtil.sha256Hex(text)` | `ContentHashUtils.sha256Hex(text)` |
| `RemoteFileFetcher.java:181-216` | JDK `MessageDigest` 流式 + 自实现 hex | **保留流式逻辑**，但 hex 编码调用工具类（如新增 `ContentHashUtils.toHexString(byte[])`） |

---

## 7 错误处理

| 场景 | 处理 |
|---|---|
| `file.getBytes()` 抛 IO 异常 | 上传失败，抛 `ServiceException`，前端报错 |
| RustFS 上传成功但 DB insert 唯一索引冲突 | catch `DuplicateKeyException` → 回收 RustFS 对象（`fileStorageService.deleteByUrl`） → 查询已存在 → 返回 `deduplicated=true` |
| `chunkEmbeddingService.embed` 失败 | 事务回滚，doc.status=failed，下次重试 |
| 向量库 `updateChunksMetadata` 失败 | 事务回滚（PG 与向量库在同一 `transactionOperations` 范围，但向量库非 XA）—— **现状已有的限制**：向量库写入失败靠业务日志告警，PG 已提交的 chunk 记录在下一次重试时被增量逻辑自愈（旧 chunks 仍能按 hash 命中复用） |
| hash 冲突（不同内容同 SHA-256） | 概率 < 10^-60，忽略；`toMap` 第三参数取第一个，保证不抛异常 |
| 同 docId 并发分块 | 现状 `startChunk` 已用 CAS（`status<>'running'`）抢占，本设计沿用 |

---

## 8 测试策略

| 层 | 测试类 | 关键断言 |
|---|---|---|
| 单元 | `ContentHashUtilsTest` | 已知向量 sha256（空串、`"abc"`、长文本） |
| 单元 | `KnowledgeDocumentServiceImplTest`（mock mapper + fileStorage） | ① 首次上传走 insert 路径；② hash 命中走 `deduplicated=true`；③ 并发冲突 catch 后回收 RustFS 对象 |
| 集成 | `ChunkIncrementalPersistTest`（Testcontainers + PG + pgvector） | ① 修中间一段 → 仅该 chunk 走 insert+embed，其余 chunk_id 不变；② 修文本不改长度 → 旧对应 chunk 被删，新 chunk 走 insert；③ chunk_index 漂移 → 复用 chunk 的 PG 与向量库 metadata 都更新；④ 完全不同文档 → 全删全插语义等价 |
| E2E | `DocumentUploadDedupE2ETest` | 同文件二次上传：第二次 `deduplicated=true` + 同 doc_id |
| 回归 | 现有 `KnowledgeDocumentServiceImplTest` 全部通过 | 不破坏现有上传/分块流程 |

---

## 9 影响范围速查

| 文件 | 改动类型 |
|---|---|
| `KnowledgeDocumentDO.java` | 加字段 `documentHash` |
| `KnowledgeDocumentMapper.java` | 加方法 `selectByKbAndHash` |
| `KnowledgeDocumentServiceImpl.java` | 改 `upload`（hash 计算 + 去重拦截）；新增 `persistChunksIncrementally` 替换 `persistChunksAndVectorsAtomically` |
| `KnowledgeDocumentVO.java` | 加字段 `deduplicated`、`deduplicatedFromDocId` |
| `KnowledgeChunkService(Impl).java` | 加 `deleteByIds`、`batchUpdateChunkIndex` |
| `VectorStoreService.java` | 加 `deleteChunksByIds`、`indexChunks`、`updateChunksMetadata` |
| `PgVectorStoreService.java` | 实现三个新方法 |
| `MilvusVectorRetrieverService` + `MilvusVectorAdminService` | 实现三个新方法 |
| `ContentHashUtils.java`（新建） | 工具类 |
| `KnowledgeChunkServiceImpl.java`、`DeduplicationPostProcessor.java`、`ChannelAttribution.java`、`RemoteFileFetcher.java` | hash 调用迁移到 `ContentHashUtils` |
| `resources/database/upgrade_v1.6_to_v1.7.sql`（新建） | 唯一约束 |
| `resources/database/schema_pg.sql` | 同步 document_hash 列与约束 |
| `frontend/.../KnowledgeDocumentsPage.tsx` + `knowledgeService.ts` | `deduplicated` 字段处理与 toast 提示 |

---

## 10 风险与开放问题

| 项 | 说明 | 缓解 |
|---|---|---|
| 向量库非 XA 一致性 | PG 提交后向量库失败 → chunk 已落库但向量缺失 | 检索路径对缺失向量容错（仅命中部分 chunk 是正常的）；下次重试触发增量时向量会被补齐 |
| Milvus `updateChunksMetadata` 实现 | Milvus 无原生 partial-update API，需 upsert 整行（含 embedding 字段） | upsert 时携带从 PG 读出的旧 embedding（chunk_id 不变，embedding 不变）——需要先查再写，多一次读 |
| 唯一约束执行时机 | 存量数据若 `document_hash` 列已有重复（不可能，列是新建），约束会加失败 | 列由 v1.6 新增，存量全为 NULL，约束对 NULL 忽略，安全 |
| `file.getBytes()` 内存压力 | 50MB 文件全量加载到内存算 sha256 | 现状 `DefaultFileStorageService.upload` 也用 `getBytes`；可在 follow-up 改流式（`MessageDigest` + `InputStream`），本期 YAGNI |
| 同 doc 内 hash 重复时的 chunk_id 对调 | Multimap FIFO 复用下，修改某个重复 chunk 时复用对象可能"对调" | 对 RAG 检索无影响（chunk_id 仅向量库主键，检索只关心 content+embedding+doc_id）；如需严格对齐原章节可升级为 `(outlinePath, hash)` 双 key，本期 YAGNI |
| 跨 doc hash 重复 | 同 hash chunk 出现在多个文档 | doc-scoped：`listByDocId(docId)` 保证只动当前 doc，跨 doc 完全隔离，无风险 |

---

## 11 后续工作（不在本 spec 范围）

- 需求 1：批量上传（独立 brainstorm）
- 需求 2：图床链接处理 + VLM 描述（独立 brainstorm）
- document_hash 流式计算（处理超大文件，避免 `getBytes` OOM）
- 跨知识库去重（基于全局 hash 表）
- chunk 历史版本（软删除 + 快照）
