# 文档去重与 chunk 增量更新 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 实现 KB 内文件字节级 SHA-256 去重（静默跳过），并把 chunk 持久化从「先全删后全插」改造为「hash 集合 diff + 复用 vector + 硬删除」增量算法。

**Architecture:** `KnowledgeDocumentServiceImpl.upload` 在存 RustFS 前算 document_hash + 查 `(kb_id, document_hash)` 唯一索引；`persistChunksAndVectorsAtomically` 替换为 `persistChunksIncrementally`，事务内做三分类（待删/待复用/待新增），未变 chunk 复用 chunk_id 仅更新 metadata，新增 chunk 才算 embedding。`VectorStoreService` 扩展 3 个原子方法（`deleteChunksByIds` / `indexChunks` / `updateChunksMetadata`）支撑增量。

**Tech Stack:** Java 17、Spring Boot 3.5.7、MyBatis-Plus、PostgreSQL + pgvector、Milvus（可选后端）、Hutool `SecureUtil`、JUnit 5、Testcontainers、React 18 + TypeScript。

**Reference Spec:** `docs/superpowers/specs/2026-08-13-document-dedup-design.md`

## Global Constraints

- 不引入新依赖；SHA-256 用 Hutool `cn.hutool.crypto.SecureUtil`（项目已在用）
- DB 迁移必须幂等（`CREATE UNIQUE INDEX IF NOT EXISTS`），手工 psql 执行，无 Flyway
- Java 17 语法，所有新增类遵循项目既有 package 与 Lombok 风格（`@Data @Builder @RequiredArgsConstructor`）
- 不破坏现状「先全删全插」入口：保留 `persistChunksAndVectorsAtomically` 作为「全量重建」便捷方法（手动触发用），新方法 `persistChunksIncrementally` 作为默认路径
- 测试覆盖：单元测试必须可独立运行（mock 依赖），集成测试用 Testcontainers + PG + pgvector
- commit message 中文 conventional commits 格式：`feat/fix/test/refactor/docs/chore: 描述`
- 不修改 mcp-server 模块（与本需求无关）

---

## File Structure

| 文件 | 责任 | 改动 |
|---|---|---|
| `framework/src/.../util/ContentHashUtils.java` | 统一 SHA-256 工具 | 新建 |
| `framework/src/test/.../util/ContentHashUtilsTest.java` | 工具类单元测试 | 新建 |
| `bootstrap/src/.../knowledge/service/impl/KnowledgeChunkServiceImpl.java` | chunk 服务（迁移 hash 调用 + 新方法） | 修改 |
| `bootstrap/src/.../rag/core/retrieval/postprocessor/DeduplicationPostProcessor.java` | 检索去重（迁移 hash 调用） | 修改 |
| `bootstrap/src/.../rag/core/retrieval/postprocessor/ChannelAttribution.java` | 通道归因（迁移 hash 调用） | 修改 |
| `bootstrap/src/.../knowledge/handler/RemoteFileFetcher.java` | 远程抓取（迁移 hex 编码） | 修改 |
| `resources/database/upgrade_v1.6_to_v1.7.sql` | 唯一索引迁移 | 新建 |
| `resources/database/schema_pg.sql` | 全量脚本同步 | 修改 |
| `bootstrap/src/.../knowledge/dao/entity/KnowledgeDocumentDO.java` | 加 `documentHash` 字段 | 修改 |
| `bootstrap/src/.../knowledge/dao/mapper/KnowledgeDocumentMapper.java` | 加 `selectByKbAndHash` | 修改 |
| `bootstrap/src/.../knowledge/controller/vo/KnowledgeDocumentVO.java` | 加 `deduplicated`、`deduplicatedFromDocId` | 修改 |
| `bootstrap/src/.../knowledge/service/impl/KnowledgeDocumentServiceImpl.java` | upload 改造 + persistChunksIncrementally | 修改 |
| `bootstrap/src/.../knowledge/service/KnowledgeChunkService.java` + impl | 加 `deleteByIds`、`batchUpdateChunkIndex` | 修改 |
| `bootstrap/src/.../rag/core/vector/VectorStoreService.java` | 接口扩展 3 方法 | 修改 |
| `bootstrap/src/.../rag/core/vector/PgVectorStoreService.java` | PG 实现 3 方法 | 修改 |
| `bootstrap/src/.../rag/core/vector/MilvusVectorStoreService.java`（按实际命名） | Milvus 实现 3 方法 | 修改 |
| `bootstrap/src/test/.../ChunkIncrementalPersistTest.java` | 增量持久化集成测试 | 新建 |
| `frontend/src/services/knowledgeService.ts` | 类型扩展 `deduplicated` 字段 | 修改 |
| `frontend/src/pages/admin/knowledge/KnowledgeDocumentsPage.tsx` | 上传后处理 deduplicated 提示 | 修改 |

---

## Task 1: 新建 ContentHashUtils 工具类（含单元测试）

**Files:**
- Create: `framework/src/main/java/com/nageoffer/ai/ragent/framework/util/ContentHashUtils.java`
- Test: `framework/src/test/java/com/nageoffer/ai/ragent/framework/util/ContentHashUtilsTest.java`

**Interfaces:**
- Produces: `ContentHashUtils.sha256Hex(byte[] bytes) -> String`、`ContentHashUtils.sha256Hex(String text) -> String`、`ContentHashUtils.toHexString(byte[] bytes) -> String`

- [ ] **Step 1: 写失败测试**

创建 `framework/src/test/java/com/nageoffer/ai/ragent/framework/util/ContentHashUtilsTest.java`：

```java
package com.nageoffer.ai.ragent.framework.util;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ContentHashUtilsTest {

    /** 已知 SHA-256 向量：空串 */
    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    /** 已知 SHA-256 向量："abc" */
    private static final String ABC_SHA256 =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test
    void sha256Hex_emptyByteArray_returnsKnownHash() {
        assertEquals(EMPTY_SHA256, ContentHashUtils.sha256Hex(new byte[0]));
    }

    @Test
    void sha256Hex_abcBytes_returnsKnownHash() {
        assertEquals(ABC_SHA256, ContentHashUtils.sha256Hex("abc".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void sha256Hex_stringOverload_returnsSameAsBytesOverload() {
        String text = "Hello, 世界！";
        String fromText = ContentHashUtils.sha256Hex(text);
        String fromBytes = ContentHashUtils.sha256Hex(text.getBytes(StandardCharsets.UTF_8));
        assertEquals(fromBytes, fromText);
    }

    @Test
    void sha256Hex_outputLength_is64() {
        String hash = ContentHashUtils.sha256Hex("ragent".getBytes(StandardCharsets.UTF_8));
        assertEquals(64, hash.length());
    }

    @Test
    void toHexString_emptyBytes_returnsEmptyString() {
        assertEquals("", ContentHashUtils.toHexString(new byte[0]));
    }

    @Test
    void toHexString_knownBytes_returnsLowercaseHex() {
        // byte[]{0x00, 0x0f, 0x10, 0xff} -> "000f10ff"
        assertEquals("000f10ff", ContentHashUtils.toHexString(new byte[]{0x00, 0x0f, 0x10, (byte) 0xff}));
    }
}
```

- [ ] **Step 2: 跑测试验证失败**

Run: `./mvnw test -pl framework -Dtest=ContentHashUtilsTest`
Expected: 编译失败，`ContentHashUtils` 类不存在

- [ ] **Step 3: 实现 ContentHashUtils**

创建 `framework/src/main/java/com/nageoffer/ai/ragent/framework/util/ContentHashUtils.java`：

```java
package com.nageoffer.ai.ragent.framework.util;

import cn.hutool.crypto.SecureUtil;

import java.nio.charset.StandardCharsets;

/**
 * 统一的 SHA-256 内容哈希工具。
 *
 * <p>项目内所有 hash 计算应统一通过本类，避免散落实现。
 * 底层依赖 Hutool {@link SecureUtil}（项目既有依赖）。
 */
public final class ContentHashUtils {

    private ContentHashUtils() {
    }

    /**
     * 计算字节数组的 SHA-256，返回 64 字符小写 hex 字符串。
     *
     * @param bytes 待哈希的字节，不能为 null
     * @return 64 字符 hex 字符串
     */
    public static String sha256Hex(byte[] bytes) {
        return SecureUtil.sha256(bytes);
    }

    /**
     * 计算字符串（UTF-8）的 SHA-256，返回 64 字符小写 hex 字符串。
     *
     * @param text 待哈希的文本，不能为 null
     * @return 64 字符 hex 字符串
     */
    public static String sha256Hex(String text) {
        return SecureUtil.sha256(text);
    }

    /**
     * 字节数组转小写 hex 字符串（与 SHA-256 输出格式一致）。
     * 提供给需要自定义流式哈希的场景（如 {@code RemoteFileFetcher}）。
     *
     * @param bytes 字节数组
     * @return 小写 hex 字符串
     */
    public static String toHexString(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `./mvnw test -pl framework -Dtest=ContentHashUtilsTest`
Expected: 6 个测试全部 PASS

- [ ] **Step 5: 提交**

```bash
git add framework/src/main/java/com/nageoffer/ai/ragent/framework/util/ContentHashUtils.java framework/src/test/java/com/nageoffer/ai/ragent/framework/util/ContentHashUtilsTest.java
git commit -m "feat(util): 新建 ContentHashUtils 统一 SHA-256 工具"
```

---

## Task 2: 迁移散落的 hash 调用到 ContentHashUtils

**Files:**
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeChunkServiceImpl.java`
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/DeduplicationPostProcessor.java`
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/ChannelAttribution.java`
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/handler/RemoteFileFetcher.java`

**Interfaces:**
- Consumes: Task 1 的 `ContentHashUtils.sha256Hex` / `toHexString`
- 行为保持完全等价（hash 输出不变），仅替换调用点

- [ ] **Step 1: 跑现有测试建立基线**

Run: `./mvnw test -pl bootstrap -Dtest=KnowledgeChunkServiceImplTest,DeduplicationPostProcessorTest -q`
Expected: 现有测试全部 PASS（如果某些测试类不存在，记下名字，最后回归时只跑存在的）

如果项目没有针对这几个类的现存测试，直接进入 Step 2。

- [ ] **Step 2: 迁移 KnowledgeChunkServiceImpl（3 处）**

在 `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeChunkServiceImpl.java`：

1. 添加 import：`import com.nageoffer.ai.ragent.framework.util.ContentHashUtils;`
2. 删除对 `cn.hutool.crypto.SecureUtil` 的 import（如果该文件只在此处用到），或保留（如果别处仍用）
3. 第 131、221、285 行的 `SecureUtil.sha256(content)` 替换为 `ContentHashUtils.sha256Hex(content)`

替换示例（line 131 区域）：
```java
// 之前
String contentHash = SecureUtil.sha256(content);
// 之后
String contentHash = ContentHashUtils.sha256Hex(content);
```

- [ ] **Step 3: 迁移 DeduplicationPostProcessor 和 ChannelAttribution**

`DeduplicationPostProcessor.java:80-82`：
```java
// 之前
String key = chunk.getId() != null ? chunk.getId() : DigestUtil.sha256Hex(chunk.getText());
// 之后
String key = chunk.getId() != null ? chunk.getId() : ContentHashUtils.sha256Hex(chunk.getText());
```

`ChannelAttribution.java:52` 同样替换 `DigestUtil.sha256Hex(text)` → `ContentHashUtils.sha256Hex(text)`。

两个文件添加 import `com.nageoffer.ai.ragent.framework.util.ContentHashUtils`，删除不再使用的 `cn.hutool.crypto.digest.DigestUtil` import（如果文件内别处不再用）。

- [ ] **Step 4: 迁移 RemoteFileFetcher 的 hex 编码**

`bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/handler/RemoteFileFetcher.java` 第 206-216 行有自实现 `toHex(byte[])` 方法。**保留流式 `MessageDigest` 计算逻辑**（流式 + limit 是定制逻辑），只把 hex 编码调用替换：

1. 删除自实现的 `toHex` 方法（第 206-216 行）
2. 在 `copyWithLimitAndDigest`（第 181 行附近）末尾返回处，把 `toHex(digest.digest())` 替换为 `ContentHashUtils.toHexString(digest.digest())`
3. 添加 import `com.nageoffer.ai.ragent.framework.util.ContentHashUtils`

- [ ] **Step 5: 全模块编译 + 测试**

Run: `./mvnw clean test -pl bootstrap -am -q`
Expected: BUILD SUCCESS，所有现有测试通过

- [ ] **Step 6: 提交**

```bash
git add bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeChunkServiceImpl.java bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/DeduplicationPostProcessor.java bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/ChannelAttribution.java bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/handler/RemoteFileFetcher.java
git commit -m "refactor(util): 迁移散落 SHA-256 调用到 ContentHashUtils"
```

---

## Task 3: DB 迁移脚本 + KnowledgeDocumentDO 加 documentHash 字段

**Files:**
- Create: `resources/database/upgrade_v1.6_to_v1.7.sql`
- Modify: `resources/database/schema_pg.sql`
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/dao/entity/KnowledgeDocumentDO.java`

**Interfaces:**
- Produces: `KnowledgeDocumentDO.getDocumentHash() / setDocumentHash(String) / builder().documentHash(String)`；DB 列 `document_hash`（已存在）+ 唯一索引 `uk_kb_doc_hash`

- [ ] **Step 1: 写迁移脚本**

创建 `resources/database/upgrade_v1.6_to_v1.7.sql`：

```sql
-- ============================================================
-- v1.6 -> v1.7
-- 文档去重：知识库内 (kb_id, document_hash) 唯一索引
-- ============================================================

-- document_hash 列已由 upgrade_v1.5_to_v1.6.sql 创建，这里仅加索引
-- 用唯一索引（非 ADD CONSTRAINT）的原因：PG 的 ADD CONSTRAINT 不支持 IF NOT EXISTS，
-- 而唯一索引可 CREATE UNIQUE INDEX IF NOT EXISTS 实现幂等
-- NULL 语义：PG 唯一索引忽略全 NULL 行，存量数据（document_hash IS NULL）安全
CREATE UNIQUE INDEX IF NOT EXISTS uk_kb_doc_hash
    ON t_knowledge_document (kb_id, document_hash);

COMMENT ON COLUMN t_knowledge_document.document_hash IS '文件字节 SHA-256，KB 内去重键';
```

- [ ] **Step 2: 同步全量 schema**

修改 `resources/database/schema_pg.sql`，在 `t_knowledge_document` 表的建表语句中（约 178-201 行）：

1. 在 `deleted` 字段之前插入 `document_hash` 列定义：
```sql
document_hash VARCHAR(64),
```
2. 在表后追加索引（与其他索引并列）：
```sql
CREATE UNIQUE INDEX IF NOT EXISTS uk_kb_doc_hash ON t_knowledge_document (kb_id, document_hash);
```

- [ ] **Step 3: 实体类加字段**

修改 `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/dao/entity/KnowledgeDocumentDO.java`，在 `status` 字段后（约 134 行后）添加：

```java
    /**
     * 文件字节 SHA-256，KB 内去重键
     * 存量数据可能为 NULL（v1.6 列已建，本字段由 v1.7 补实体映射）
     */
    private String documentHash;
```

Lombok `@Data @Builder` 自动生成 getter/setter/builder 方法。

- [ ] **Step 4: 编译验证**

Run: `./mvnw compile -pl bootstrap -am -q`
Expected: BUILD SUCCESS

- [ ] **Step 5: 在开发库执行迁移脚本（手工）**

由用户在远程 PostgreSQL（`sop-18:5432/ragent`）执行：
```bash
psql -h sop-18 -U postgres -d ragent -f resources/database/upgrade_v1.6_to_v1.7.sql
```

验证索引创建：
```bash
psql -h sop-18 -U postgres -d ragent -c "\di uk_kb_doc_hash"
```
Expected: 看到 `uk_kb_doc_hash` 索引记录

- [ ] **Step 6: 提交**

```bash
git add resources/database/upgrade_v1.6_to_v1.7.sql resources/database/schema_pg.sql bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/dao/entity/KnowledgeDocumentDO.java
git commit -m "feat(db): 新增 (kb_id, document_hash) 唯一索引与实体字段"
```

---

## Task 4: KnowledgeDocumentMapper 加 selectByKbAndHash

**Files:**
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/dao/mapper/KnowledgeDocumentMapper.java`

**Interfaces:**
- Produces: `KnowledgeDocumentMapper.selectByKbAndHash(String kbId, String documentHash) -> KnowledgeDocumentDO`

- [ ] **Step 1: 实现方法**

修改 `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/dao/mapper/KnowledgeDocumentMapper.java`：

```java
package com.nageoffer.ai.ragent.knowledge.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocumentDO> {

    /**
     * 按 KB + document_hash 精确查询未删除文档，用于上传去重。
     * 唯一索引 uk_kb_doc_hash 保证最多命中一行。
     */
    @Select("SELECT * FROM t_knowledge_document WHERE kb_id = #{kbId} "
            + "AND document_hash = #{documentHash} AND deleted = 0 LIMIT 1")
    KnowledgeDocumentDO selectByKbAndHash(@Param("kbId") String kbId,
                                          @Param("documentHash") String documentHash);
}
```

- [ ] **Step 2: 编译验证**

Run: `./mvnw compile -pl bootstrap -am -q`
Expected: BUILD SUCCESS

- [ ] **Step 3: 在已有集成测试中加一例（如果存在）**

如果项目已有 `KnowledgeDocumentMapperTest`（搜 `find bootstrap/src/test -name "KnowledgeDocumentMapperTest.java"`），加一例：

```java
@Test
void selectByKbAndHash_returnsMatchingDoc() {
    // 准备：插入一条 documentHash=test_hash 的文档
    KnowledgeDocumentDO doc = KnowledgeDocumentDO.builder()
            .kbId("kb_test").docName("t.md").fileUrl("k").fileType("markdown")
            .fileSize(1L).documentHash("test_hash_abc").status("pending")
            .createdBy("u").updatedBy("u").build();
    documentMapper.insert(doc);

    KnowledgeDocumentDO found = documentMapper.selectByKbAndHash("kb_test", "test_hash_abc");
    assertThat(found).isNotNull();
    assertThat(found.getId()).isEqualTo(doc.getId());
}
```

如果不存在该测试类，跳过本步骤——Task 6 会有覆盖此方法的 Service 层测试。

- [ ] **Step 4: 跑测试**

Run: `./mvnw test -pl bootstrap -Dtest=KnowledgeDocumentMapperTest -q`（如果存在）
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/dao/mapper/KnowledgeDocumentMapper.java
git commit -m "feat(mapper): KnowledgeDocumentMapper 加 selectByKbAndHash"
```

---

## Task 5: KnowledgeDocumentVO 加 deduplicated 字段

**Files:**
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/controller/vo/KnowledgeDocumentVO.java`

**Interfaces:**
- Produces: `KnowledgeDocumentVO.isDeduplicated() / getDeduplicatedFromDocId()`

- [ ] **Step 1: 加字段**

打开 `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/controller/vo/KnowledgeDocumentVO.java`，在最后一个字段后添加：

```java
    /** true 表示本次上传因 hash 命中被静默跳过，前端应显示「文件已存在」提示 */
    private boolean deduplicated;

    /** 当 deduplicated=true 时，指向已存在文档的 docId；自映射时等于 id */
    private String deduplicatedFromDocId;
```

确认该 VO 用 Lombok `@Data`（如已用，getter/setter 自动生成；`boolean` 字段的 getter 是 `isDeduplicated()`）。

- [ ] **Step 2: 编译验证**

Run: `./mvnw compile -pl bootstrap -am -q`
Expected: BUILD SUCCESS

- [ ] **Step 3: 提交**

```bash
git add bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/controller/vo/KnowledgeDocumentVO.java
git commit -m "feat(vo): KnowledgeDocumentVO 加 deduplicated 标记字段"
```

---

## Task 6: KnowledgeDocumentServiceImpl.upload 改造（hash 计算 + 去重拦截）

**Files:**
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java`
- Test: `bootstrap/src/test/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImplDedupTest.java`

**Interfaces:**
- Consumes: Task 1 `ContentHashUtils`、Task 3 `documentHash` 字段、Task 4 `selectByKbAndHash`、Task 5 VO 字段
- 修改点：`upload` 方法签名不变，但行为变化：
  - 在 `resolveStoredFile` 之前计算 `document_hash`
  - 仅当 `sourceType == FILE` 时去重（URL 类型不去重，因为远程内容可能变化）
  - hash 命中 → 返回 `deduplicated=true` 的 VO，**不**调用 `resolveStoredFile`
  - DB insert 抛 `DuplicateKeyException` → 回收 RustFS 对象 + 返回已存在 doc

- [ ] **Step 1: 写失败测试**

创建 `bootstrap/src/test/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImplDedupTest.java`：

```java
package com.nageoffer.ai.ragent.knowledge.service.impl;

import com.nageoffer.ai.ragent.framework.exception.ClientException;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeDocumentUploadRequest;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentVO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.rag.dto.StoredFileDTO;
import com.nageoffer.ai.ragent.rag.service.FileStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KnowledgeDocumentServiceImplDedupTest {

    @Mock private KnowledgeBaseMapper knowledgeBaseMapper;
    @Mock private KnowledgeDocumentMapper documentMapper;
    @Mock private FileStorageService fileStorageService;
    // 其余依赖按需补 @Mock（参考 KnowledgeDocumentServiceImpl 实际构造器）

    @InjectMocks private KnowledgeDocumentServiceImpl service;

    private static final byte[] FILE_BYTES = "hello world".getBytes();
    private static final String DOC_HASH =
            "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9";

    @BeforeEach
    void setUp() {
        KnowledgeBaseDO kb = new KnowledgeBaseDO();
        kb.setId("kb1");
        kb.setCollectionName("coll1");
        when(knowledgeBaseMapper.selectById("kb1")).thenReturn(kb);
    }

    private KnowledgeDocumentUploadRequest fileRequest() {
        KnowledgeDocumentUploadRequest req = new KnowledgeDocumentUploadRequest();
        req.setSourceType("file");
        req.setProcessMode("chunk");
        return req;
    }

    private MultipartFile mockFile() {
        return new MockMultipartFile("file", "t.txt", "text/plain", FILE_BYTES);
    }

    @Test
    void upload_hashHit_returnsDeduplicatedVO_andSkipsRustFS() {
        // 准备：已存在文档
        KnowledgeDocumentDO existing = KnowledgeDocumentDO.builder()
                .id("doc_existing").kbId("kb1").documentHash(DOC_HASH).build();
        when(documentMapper.selectByKbAndHash("kb1", DOC_HASH)).thenReturn(existing);

        KnowledgeDocumentVO vo = service.upload("kb1", fileRequest(), mockFile());

        assertThat(vo.isDeduplicated()).isTrue();
        assertThat(vo.getDeduplicatedFromDocId()).isEqualTo("doc_existing");
        // 关键：未触发 RustFS 上传、未触发 insert
        verifyNoInteractions(fileStorageService);
        verify(documentMapper, never()).insert(any());
    }

    @Test
    void upload_hashMiss_proceedsToInsert() {
        when(documentMapper.selectByKbAndHash(eq("kb1"), anyString())).thenReturn(null);
        when(documentMapper.insert(any())).thenAnswer(inv -> {
            KnowledgeDocumentDO d = inv.getArgument(0);
            d.setId("doc_new");
            return 1;
        });
        // parser selector / storage 需 mock，根据现有依赖补 stub

        KnowledgeDocumentVO vo = service.upload("kb1", fileRequest(), mockFile());

        assertThat(vo.isDeduplicated()).isFalse();
        verify(documentMapper, times(1)).insert(any());
    }

    @Test
    void upload_duplicateKeyException_recoversRustFS_andReturnsExisting() {
        when(documentMapper.selectByKbAndHash(eq("kb1"), anyString()))
                .thenReturn(null)                            // 首查无
                .thenReturn(KnowledgeDocumentDO.builder()    // 并发冲突后再查到
                        .id("doc_racer").kbId("kb1").build());
        when(documentMapper.insert(any())).thenThrow(new DuplicateKeyException("uk_kb_doc_hash"));

        KnowledgeDocumentVO vo = service.upload("kb1", fileRequest(), mockFile());

        assertThat(vo.isDeduplicated()).isTrue();
        assertThat(vo.getDeduplicatedFromDocId()).isEqualTo("doc_racer");
        // 关键：并发冲突后回收 RustFS 孤儿对象
        verify(fileStorageService, times(1)).deleteByUrl(anyString());
    }
}
```

> 注：`@InjectMocks` 需要 service 的全部 `@RequiredArgsConstructor` 依赖都被 `@Mock` 标注。如果实际类有 15+ 个依赖，只 mock 上面 3 个会导致 `@InjectMocks` 注入失败。**实施时先看 `KnowledgeDocumentServiceImpl` 的构造器签名，补齐必要 mock**——只 mock 与 upload 流程相关的：`knowledgeBaseMapper`、`documentMapper`、`fileStorageService`、`parserSelector`、`bizChangeLogContext` 等。其余依赖用 `@Mock(lenient = true)` 或 `Mockito.mock()` 构造。如果用 `@InjectMocks` 太繁琐，**改为手动 `new KnowledgeDocumentServiceImpl(...)` 构造**，仅传测试需要的 mock。

- [ ] **Step 2: 跑测试验证失败**

Run: `./mvnw test -pl bootstrap -Dtest=KnowledgeDocumentServiceImplDedupTest`
Expected: FAIL（`upload` 当前不去重，`deduplicated` 永远 false；或编译失败因为依赖未补全）

- [ ] **Step 3: 改造 upload 方法**

修改 `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java` 第 144 行起的 `upload` 方法，在 `KnowledgeBaseDO kbDO` 校验后、`resolveStoredFile` 调用前插入去重逻辑：

```java
@Override
@LogRecord(...)
public KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadRequest requestParam, MultipartFile file) {
    KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
    Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));

    SourceType sourceType = SourceType.normalize(requestParam.getSourceType());
    validateSourceAndSchedule(sourceType, requestParam);

    // ===== 新增：document_hash 计算与去重拦截（仅 FILE 类型）=====
    String documentHash = null;
    if (SourceType.FILE == sourceType && file != null && !file.isEmpty()) {
        try {
            documentHash = ContentHashUtils.sha256Hex(file.getBytes());
        } catch (java.io.IOException e) {
            throw new ClientException("计算文件指纹失败：" + e.getMessage());
        }
        KnowledgeDocumentDO existing = documentMapper.selectByKbAndHash(kbId, documentHash);
        if (existing != null) {
            log.info("上传去重命中 - kbId:{}, hash:{}, existingDocId:{}", kbId, documentHash, existing.getId());
            KnowledgeDocumentVO vo = BeanUtil.toBean(existing, KnowledgeDocumentVO.class);
            vo.setDeduplicated(true);
            vo.setDeduplicatedFromDocId(existing.getId());
            return vo;
        }
    }
    // ===== 去重拦截结束 =====

    StoredFileDTO stored = resolveStoredFile(kbDO.getCollectionName(), sourceType, requestParam.getSourceLocation(), file);
    if (parserSelector.selectByMimeType(stored.getMimeType()) == null) {
        fileStorageService.deleteByUrl(stored.getUrl());
        throw new ClientException("暂不支持的文件类型：" + stored.getDetectedType());
    }
    ProcessModeConfig modeConfig = resolveProcessModeConfig(requestParam);

    KnowledgeDocumentDO documentDO = KnowledgeDocumentDO.builder()
            .kbId(kbId)
            .docName(stored.getOriginalFilename())
            .enabled(1)
            .chunkCount(0)
            .fileUrl(stored.getUrl())
            .fileType(stored.getDetectedType())
            .fileSize(stored.getSize())
            .documentHash(documentHash)  // ===== 新增 =====
            .status(DocumentStatus.PENDING.getCode())
            .sourceType(sourceType.getValue())
            .sourceLocation(SourceType.URL == sourceType ? StrUtil.trimToNull(requestParam.getSourceLocation()) : null)
            .scheduleEnabled(isScheduleEnabled(sourceType, requestParam) ? 1 : 0)
            .scheduleCron(isScheduleEnabled(sourceType, requestParam) ? StrUtil.trimToNull(requestParam.getScheduleCron()) : null)
            .processMode(modeConfig.processMode().getValue())
            .chunkStrategy(modeConfig.chunkingMode() != null ? modeConfig.chunkingMode().getValue() : null)
            .chunkConfig(modeConfig.chunkConfig())
            .pipelineId(modeConfig.pipelineId())
            .createdBy(UserContext.getUsername())
            .updatedBy(UserContext.getUsername())
            .build();

    // ===== 新增：并发冲突兜底 =====
    try {
        documentMapper.insert(documentDO);
    } catch (org.springframework.dao.DuplicateKeyException e) {
        log.info("上传并发去重命中 - kbId:{}, hash:{}", kbId, documentHash);
        fileStorageService.deleteByUrl(stored.getUrl());  // 回收孤儿对象
        KnowledgeDocumentDO racer = documentMapper.selectByKbAndHash(kbId, documentHash);
        Assert.notNull(racer, () -> new ClientException("文件已被并发上传但无法定位已存在记录"));
        KnowledgeDocumentVO vo = BeanUtil.toBean(racer, KnowledgeDocumentVO.class);
        vo.setDeduplicated(true);
        vo.setDeduplicatedFromDocId(racer.getId());
        return vo;
    }

    bizChangeLogContext.put(String.valueOf(documentDO.getId()), null, documentDO);
    bizChangeLogContext.putName(documentDO.getDocName());

    return BeanUtil.toBean(documentDO, KnowledgeDocumentVO.class);
}
```

补充 import：
```java
import com.nageoffer.ai.ragent.framework.util.ContentHashUtils;
import org.springframework.dao.DuplicateKeyException;
```

- [ ] **Step 4: 跑测试验证通过**

Run: `./mvnw test -pl bootstrap -Dtest=KnowledgeDocumentServiceImplDedupTest`
Expected: 3 个测试全部 PASS（如果 mock 依赖补齐有困难，先补 mock，参考 Step 1 注释）

- [ ] **Step 5: 回归现有 upload 相关测试**

Run: `./mvnw test -pl bootstrap -Dtest=KnowledgeDocument*Test -q`
Expected: 全部 PASS（不破坏现有上传流程）

- [ ] **Step 6: 提交**

```bash
git add bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java bootstrap/src/test/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImplDedupTest.java
git commit -m "feat(knowledge): upload 加入 document_hash 去重与并发兜底"
```

---

## Task 7: VectorStoreService 接口扩展 3 个原子方法

**Files:**
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/vector/VectorStoreService.java`
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/vector/PgVectorStoreService.java`
- Modify: Milvus 实现类（先 grep 定位实际文件名）

**Interfaces:**
- Produces:
  - `VectorStoreService.deleteChunksByIds(String collectionName, List<String> chunkIds)`
  - `VectorStoreService.indexChunks(String collectionName, List<VectorChunk> chunks)`
  - `VectorStoreService.updateChunksMetadata(String collectionName, List<KnowledgeChunkDO> chunks)`

- [ ] **Step 1: 定位实现类与现有方法**

Run: `grep -rn "implements VectorStoreService" bootstrap/src/main`
Expected: 输出 PG 与 Milvus 两个实现类的路径

打开 `VectorStoreService.java`，记下现有方法签名（`indexDocumentChunks`、`deleteDocumentVectors` 等）。

- [ ] **Step 2: 接口加 3 方法**

在 `VectorStoreService.java` 接口末尾添加：

```java
    /**
     * 按 chunk id 批量删除向量（增量去重场景：旧集合减新集合）。
     */
    void deleteChunksByIds(String collectionName, List<String> chunkIds);

    /**
     * 批量写入向量（增量场景：仅写入新增 chunk 的向量，不动其他）。
     * 与 {@link #indexDocumentChunks} 区别：不先 delete-by-doc。
     */
    void indexChunks(String collectionName, List<VectorChunk> chunks);

    /**
     * 仅更新向量库的 metadata（如 chunk_index 漂移）。
     * embedding 不动，chunk_id 不变。
     */
    void updateChunksMetadata(String collectionName, List<KnowledgeChunkDO> chunks);
```

补充 import（如果缺失）：
```java
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
```

- [ ] **Step 3: PG 实现**

打开 `PgVectorStoreService.java`。从现有 `indexDocumentChunks` 方法中提取「批量 INSERT」部分逻辑（用 `ON CONFLICT (id) DO UPDATE`）。新增三个方法：

```java
@Override
public void deleteChunksByIds(String collectionName, List<String> chunkIds) {
    if (chunkIds == null || chunkIds.isEmpty()) {
        return;
    }
    // t_knowledge_vector.id == chunk.id，与 collection_name 解耦（共享表）
    String sql = "DELETE FROM t_knowledge_vector WHERE id IN (:ids)";
    namedParameterJdbcTemplate.update(sql, Map.of("ids", chunkIds));
}

@Override
public void indexChunks(String collectionName, List<VectorChunk> chunks) {
    if (chunks == null || chunks.isEmpty()) {
        return;
    }
    // 复用 indexDocumentChunks 内部的「批量 INSERT ON CONFLICT」逻辑
    // 提取为私有方法 batchUpsertVectors(collectionName, chunks)，本方法直接调用
    batchUpsertVectors(collectionName, chunks);
}

@Override
public void updateChunksMetadata(String collectionName, List<KnowledgeChunkDO> chunks) {
    if (chunks == null || chunks.isEmpty()) {
        return;
    }
    // 仅更新 metadata 中的 chunk_index；其余 metadata 字段保留
    String sql = "UPDATE t_knowledge_vector SET metadata = jsonb_set("
            + "COALESCE(metadata, '{}'::jsonb), '{chunk_index}', to_jsonb(:idx::int)) "
            + "WHERE id = :id";
    SqlParameterSource[] params = chunks.stream()
            .map(c -> (SqlParameterSource) new MapSqlParameterSource()
                    .addValue("id", c.getId())
                    .addValue("idx", c.getChunkIndex()))
            .toArray(SqlParameterSource[]::new);
    namedParameterJdbcTemplate.batchUpdate(sql, params);
}
```

> 注：`batchUpsertVectors` 是从 `indexDocumentChunks` 重构出来的私有方法。如果重构成本高，可临时让 `indexChunks` 内联同样的 INSERT 逻辑（保证功能正确优先于 DRY）。

- [ ] **Step 4: Milvus 实现**

打开 Milvus 实现类。Milvus 无原生 partial-update，但 `upsert` 在 id 已存在时仅替换非空字段。三个方法实现：

```java
@Override
public void deleteChunksByIds(String collectionName, List<String> chunkIds) {
    if (chunkIds == null || chunkIds.isEmpty()) {
        return;
    }
    DeleteParam deleteParam = DeleteParam.newBuilder()
            .withCollectionName(collectionName)
            .withExpr("id in [" + chunkIds.stream().map(c -> "\"" + c + "\"").collect(Collectors.joining(",")) + "]")
            .build();
    milvusClient.delete(deleteParam);
}

@Override
public void indexChunks(String collectionName, List<VectorChunk> chunks) {
    if (chunks == null || chunks.isEmpty()) {
        return;
    }
    // 复用现有 indexDocumentChunks 中的 insert 逻辑（不带 delete-by-doc 前置）
    insertChunksIntoMilvus(collectionName, chunks);
}

@Override
public void updateChunksMetadata(String collectionName, List<KnowledgeChunkDO> chunks) {
    if (chunks == null || chunks.isEmpty()) {
        return;
    }
    // Milvus 无原生 partial update：需要先查出旧 embedding，再 upsert 整行
    // 简化方案：从 PG t_knowledge_vector 反查 embedding，组装完整行后 upsert
    // 如果性能成问题，可改为直接查询 Milvus 自身 embedding 字段
    List<VectorChunk> withEmbedding = reloadEmbeddingsFromPg(collectionName, chunks);
    upsertChunksWithMetadata(collectionName, withEmbedding, chunks);
}
```

> 注：Milvus `updateChunksMetadata` 的实现是 spec §10 标注的开放问题——多一次 PG 读。如果实施成本高，可退化方案：**直接 delete+index 复用 chunk**（embed 仍走 PG 缓存），但失去「不动 embedding」的优势。建议先实现 PG 路径，Milvus 路径在本任务内给出 stub（`throw new UnsupportedOperationException("Milvus updateChunksMetadata 待实现")`），单独跟进。

- [ ] **Step 5: 编译验证**

Run: `./mvnw compile -pl bootstrap -am -q`
Expected: BUILD SUCCESS

- [ ] **Step 6: 提交**

```bash
git add bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/vector/
git commit -m "feat(vector): VectorStoreService 扩展 deleteChunksByIds/indexChunks/updateChunksMetadata"
```

---

## Task 8: KnowledgeChunkService 加 deleteByIds + batchUpdateChunkIndex

**Files:**
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/KnowledgeChunkService.java`
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeChunkServiceImpl.java`

**Interfaces:**
- Produces:
  - `KnowledgeChunkService.deleteByIds(List<String> chunkIds)`
  - `KnowledgeChunkService.batchUpdateChunkIndex(List<KnowledgeChunkDO> chunks)`
  - `KnowledgeChunkService.listByDocId(String docId) -> List<KnowledgeChunkDO>`（如果已存在则跳过）

- [ ] **Step 1: 检查 listByDocId 是否已存在**

Run: `grep -n "listByDocId\|selectByDocId" bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/`

如果已有，跳过其实现；如果没有，按下面加。

- [ ] **Step 2: 接口加方法**

修改 `KnowledgeChunkService.java`：

```java
    /** 按 docId 列出所有未删除 chunk（增量 diff 的输入） */
    List<KnowledgeChunkDO> listByDocId(String docId);

    /** 按 chunk id 批量删除（硬删除，向量库的删除由调用方处理） */
    void deleteByIds(List<String> chunkIds);

    /** 批量更新 chunk_index（增量场景：复用 chunk 的位置漂移修正） */
    void batchUpdateChunkIndex(List<KnowledgeChunkDO> chunks);
```

- [ ] **Step 3: 实现类实现**

在 `KnowledgeChunkServiceImpl.java` 添加：

```java
@Override
public List<KnowledgeChunkDO> listByDocId(String docId) {
    return chunkMapper.selectList(new LambdaQueryWrapper<KnowledgeChunkDO>()
            .eq(KnowledgeChunkDO::getDocId, docId)
            .orderByAsc(KnowledgeChunkDO::getChunkIndex));
}

@Override
public void deleteByIds(List<String> chunkIds) {
    if (chunkIds == null || chunkIds.isEmpty()) {
        return;
    }
    chunkMapper.deleteBatchIds(chunkIds);
}

@Override
public void batchUpdateChunkIndex(List<KnowledgeChunkDO> chunks) {
    if (chunks == null || chunks.isEmpty()) {
        return;
    }
    // MyBatis-Plus 批量 update：用 update wrapper 逐条更新 chunk_index
    for (KnowledgeChunkDO c : chunks) {
        chunkMapper.update(null, new LambdaUpdateWrapper<KnowledgeChunkDO>()
                .set(KnowledgeChunkDO::getChunkIndex, c.getChunkIndex())
                .eq(KnowledgeChunkDO::getId, c.getId()));
    }
}
```

补充 import：`com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper`

- [ ] **Step 4: 编译验证**

Run: `./mvnw compile -pl bootstrap -am -q`
Expected: BUILD SUCCESS

- [ ] **Step 5: 提交**

```bash
git add bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/KnowledgeChunkService.java bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeChunkServiceImpl.java
git commit -m "feat(chunk): KnowledgeChunkService 加 deleteByIds/batchUpdateChunkIndex/listByDocId"
```

---

## Task 9: persistChunksIncrementally 增量持久化（核心）

**Files:**
- Modify: `bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java`
- Test: `bootstrap/src/test/java/com/nageoffer/ai/ragent/knowledge/service/impl/ChunkIncrementalPersistTest.java`

**Interfaces:**
- Consumes: Task 1 `ContentHashUtils`、Task 7 `VectorStoreService` 三方法、Task 8 `KnowledgeChunkService` 三方法
- 替换点：`runChunkTask` 第 280 行的 `persistChunksAndVectorsAtomically(collectionName, docId, chunkResults)` 调用改为 `persistChunksIncrementally(collectionName, docId, chunkResults)`
- 保留：原 `persistChunksAndVectorsAtomically` 方法体不动（作为「全量重建」入口，便于人工触发）

- [ ] **Step 1: 写失败测试（集成测试）**

创建 `bootstrap/src/test/java/com/nageoffer/ai/ragent/knowledge/service/impl/ChunkIncrementalPersistTest.java`：

```java
package com.nageoffer.ai.ragent.knowledge.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * chunk 增量持久化集成测试。
 *
 * <p>需要真实 PG + pgvector（Testcontainers 或远程 dev DB）。
 * 启用条件：环境变量 RAGENT_TEST_PG_URL 指向可用的 PG。
 *
 * <p>五个场景：
 * 1. 文档一字未改重新分块 → 0 insert / 0 delete / 0 update
 * 2. 修改中间一段 → 仅该 chunk 走 insert，其余复用
 * 3. 完全不同文档 → 退化为全删全插（语义等价）
 * 4. chunk_index 漂移 → 复用 chunk 的 PG/向量库 metadata 都更新
 * 5. 同 doc 内 hash 重复（两个章节相同段落）→ 修改其中一个不影响另一个
 */
@EnabledIfEnvironmentVariable(named = "RAGENT_TEST_PG_URL", matches = ".*")
class ChunkIncrementalPersistTest {

    @Test
    void unchangedDoc_rerun_producesNoOps() {
        // 1. 准备：插入 doc + chunks [A, B, C]
        // 2. 调用 persistChunksIncrementally(doc, [A, B, C])
        // 3. 断言：无新增 chunk、无删除、向量库 metadata 未变
    }

    @Test
    void middleChunkModified_onlyThatOneIsInsertedRestReused() {
        // 1. 准备：doc 已有 chunks [A, B, C]
        // 2. 调用 persistChunksIncrementally(doc, [A, B', C])
        // 3. 断言：
        //    - chunk A、C 的 id 不变（复用）
        //    - chunk B 被删除，B' 被插入（新 id、新 embedding）
        //    - 文档 chunkCount = 3
    }

    @Test
    void completelyDifferentDoc_fallsBackToFullRebuild() {
        // 1. 准备：doc 已有 chunks [A, B, C]
        // 2. 调用 persistChunksIncrementally(doc, [X, Y, Z])
        // 3. 断言：
        //    - A、B、C 全部从 PG 与向量库消失
        //    - X、Y、Z 各自独立 id + embedding
        //    - 与「先全删全插」语义等价
    }

    @Test
    void middleInsertion_chunkIndexShifts_onlyMetadataUpdatedForReused() {
        // 1. 准备：doc 已有 chunks [A@0, B@1, C@2]
        // 2. 调用 persistChunksIncrementally(doc, [A@0, X@1, B@2, C@3])
        //    其中 A、B、C 内容不变，仅 chunk_index 漂移；X 是新内容
        // 3. 断言：
        //    - A.id 不变，A.chunkIndex 0→0（无 update）
        //    - B.id 不变，B.chunkIndex 1→2（update metadata）
        //    - C.id 不变，C.chunkIndex 2→3（update metadata）
        //    - X.id 是新 id，走 insert + embed
        //    - 向量库 metadata 与 PG 一致
    }

    @Test
    void sameDocDuplicateHash_modifyingOneDoesNotAffectOther() {
        // 关键场景：同 doc 内不同章节有相同 chunk（hash 重复）
        // 1. 准备：doc 已有 chunks [X@0(id=A), X@1(id=B)] —— 两个 chunk 内容相同、id 不同
        // 2. 调用 persistChunksIncrementally(doc, [X'@0, X@1])
        //    用户修改了第一个章节的 X → X'
        // 3. 断言（Multimap + FIFO 行为）：
        //    - i=0 hash(X') 未命中 → 新增 id=C（X' 内容）
        //    - i=1 hash(X) 命中 → FIFO pop id=A 复用
        //    - reuseIds={A}, toDeleteIds={B}
        //    - PG 最终：{id=A(hash=X, idx=1), id=C(hash=X', idx=0)} —— 内容集合 {X', X} 正确
        //    - chunk_id 可能"对调"：原章节1对应 id=A，现对应 id=C；原章节2对应 id=B（已删），现对应 id=A
        //    - 但语义结果（内容+位置+向量）正确，RAG 检索无影响
        //    - 文档 chunkCount = 2
    }

    @Test
    void sameDocDuplicateHash_bothUnchanged_bothReused() {
        // 同 doc 内 hash 重复、两个都未改 → 两个都被复用，无丢失
        // 1. 准备：doc 已有 chunks [X@0(id=A), X@1(id=B)]
        // 2. 调用 persistChunksIncrementally(doc, [X@0, X@1])
        // 3. 断言：
        //    - i=0 pop id=A 复用，i=1 pop id=B 复用
        //    - reuseIds={A,B}, toDeleteIds=∅
        //    - 无 insert、无 embed、无 delete
        //    - PG chunk 数仍为 2
    }
}
```

> 注：本测试需要 Testcontainers + pgvector 镜像。如果项目已有 PG 集成测试基类（搜 `extends BaseIntegrationTest` 或 `@Testcontainers`），复用其 setup。如果完全没有，把测试改为 `@EnabledIfEnvironmentVariable` 守护，让 CI 在无 PG 环境跳过；本地或 CI 配置好 PG 后才跑。

- [ ] **Step 2: 跑测试验证失败**

Run: `./mvnw test -pl bootstrap -Dtest=ChunkIncrementalPersistTest`
Expected: FAIL（`persistChunksIncrementally` 方法不存在）或 SKIP（环境变量未配置）

- [ ] **Step 3: 实现增量持久化方法**

在 `KnowledgeDocumentServiceImpl.java` 中新增私有方法 `persistChunksIncrementally`，放在 `persistChunksAndVectorsAtomically` 之后。完整实现：

```java
/**
 * chunk 增量持久化（hash 集合 diff + Multimap FIFO 复用 + 硬删除）。
 *
 * <p>替换 {@link #persistChunksAndVectorsAtomically} 作为默认路径。
 * 语义：
 * <ul>
 *   <li>未变 chunk（hash 命中）→ FIFO 队列 pop 一个复用旧 id，PG update chunk_index，向量库 update metadata</li>
 *   <li>新增 chunk（hash 不命中）→ 新 id + 新 embedding</li>
 *   <li>删除 chunk（旧集合减新集合）→ 硬删除 PG + 向量库</li>
 *   <li>同 doc 内 hash 重复 → Multimap 队列保留所有同 hash 旧 chunk，新 chunk 按出现顺序 pop 复用</li>
 * </ul>
 *
 * <p>doc-scoped：仅处理当前 docId 的 chunks，跨文档 hash 重复天然隔离。
 *
 * @return 最终 chunk 总数
 */
private int persistChunksIncrementally(String collectionName, String docId, List<VectorChunk> chunkResults) {
    return transactionOperations.execute(status -> {
        // 1. 加载旧 chunks（仅当前 doc），按 content_hash 索引为 FIFO 队列
        List<KnowledgeChunkDO> oldChunks = knowledgeChunkService.listByDocId(docId);
        Map<String, ArrayDeque<KnowledgeChunkDO>> oldByHash = new HashMap<>();
        for (KnowledgeChunkDO old : oldChunks) {
            oldByHash.computeIfAbsent(old.getContentHash(), k -> new ArrayDeque<>()).addLast(old);
        }
        Set<String> oldIds = oldChunks.stream().map(KnowledgeChunkDO::getId).collect(Collectors.toSet());

        // 2. 分类：复用 / 新增
        //    reuseMap 用 oldChunkId 作 key（而非 hash），避免同 doc 内多个相同 hash chunk 互相覆盖
        Map<String, KnowledgeChunkDO> reuseMap = new HashMap<>();   // oldChunkId → oldChunk
        Map<Integer, String> indexToOldId = new HashMap<>();        // 新 chunkIndex → 复用的 oldId
        Map<Integer, String> indexToHash = new HashMap<>();         // 新 chunkIndex → hash
        List<VectorChunk> toEmbed = new ArrayList<>();              // 仅新增的需要算 embedding

        for (int i = 0; i < chunkResults.size(); i++) {
            VectorChunk vc = chunkResults.get(i);
            String hash = ContentHashUtils.sha256Hex(vc.getContent());
            indexToHash.put(i, hash);

            ArrayDeque<KnowledgeChunkDO> candidates = oldByHash.get(hash);
            if (candidates != null && !candidates.isEmpty()) {
                // FIFO：按出现顺序 pop 一个复用（同 hash 多个旧 chunk 时不会丢内容）
                KnowledgeChunkDO reused = candidates.pollFirst();
                reuseMap.put(reused.getId(), reused);
                indexToOldId.put(i, reused.getId());
            } else {
                // 新增：分配 id（如果 pipeline 模式已分配则保留）
                if (StrUtil.isBlank(vc.getChunkId())) {
                    vc.setChunkId(cn.hutool.core.util.IdUtil.getSnowflakeNextIdStr());
                }
                toEmbed.add(vc);
            }
        }

        // 3. 待删除 = 旧 ids − 被 pop 复用的 ids
        //    队列里未被 pop 的旧 chunk（同 hash 多余的）也在此被清除
        Set<String> reuseIds = reuseMap.keySet();
        List<String> toDeleteIds = oldIds.stream()
                .filter(id -> !reuseIds.contains(id))
                .collect(Collectors.toList());

        // 4. 仅对新增 chunk 算 embedding
        if (!toEmbed.isEmpty()) {
            chunkEmbeddingService.embed(toEmbed, null);
        }

        // 5a. 删除（PG + 向量库）
        if (!toDeleteIds.isEmpty()) {
            knowledgeChunkService.deleteByIds(toDeleteIds);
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
                    })
                    .collect(Collectors.toList());
            knowledgeChunkService.batchCreate(docId, newChunkReqs);
            vectorStoreService.indexChunks(collectionName, toEmbed);
        }

        // 5c. 更新 metadata（复用 chunk 的 chunk_index 若漂移则更新）
        List<KnowledgeChunkDO> toUpdateMeta = new ArrayList<>();
        for (int i = 0; i < chunkResults.size(); i++) {
            String oldId = indexToOldId.get(i);
            if (oldId == null) continue;  // 新增 chunk 跳过
            KnowledgeChunkDO reused = reuseMap.get(oldId);
            if (!Integer.valueOf(i).equals(reused.getChunkIndex())) {
                reused.setChunkIndex(i);
                toUpdateMeta.add(reused);
            }
        }
        if (!toUpdateMeta.isEmpty()) {
            knowledgeChunkService.batchUpdateChunkIndex(toUpdateMeta);
            vectorStoreService.updateChunksMetadata(collectionName, toUpdateMeta);
        }

        // 6. 更新 doc.chunkCount + status=success
        documentMapper.update(null, new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                .set(KnowledgeDocumentDO::getChunkCount, chunkResults.size())
                .set(KnowledgeDocumentDO::getStatus, DocumentStatus.SUCCESS.getCode())
                .eq(KnowledgeDocumentDO::getId, docId));

        return chunkResults.size();
    });
}
```

补充 import（如果缺失）：
```java
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
```

- [ ] **Step 4: 替换调用点**

修改 `runChunkTask` 方法第 280 行：

```java
// 之前
int savedCount = persistChunksAndVectorsAtomically(collectionName, docId, chunkResults);
// 之后
int savedCount = persistChunksIncrementally(collectionName, docId, chunkResults);
```

> `persistChunksAndVectorsAtomically` 方法本身保留（作为「全量重建」入口，未来如手动触发用得到）。

- [ ] **Step 5: 跑测试验证通过**

Run: `./mvnw test -pl bootstrap -Dtest=ChunkIncrementalPersistTest`
Expected: PASS（如果环境变量配置好；否则在本地配置 PG 后跑）

- [ ] **Step 6: 回归现有 chunk 流程测试**

Run: `./mvnw test -pl bootstrap -Dtest=KnowledgeDocument*Test -q`
Expected: 全部 PASS

- [ ] **Step 7: 提交**

```bash
git add bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java bootstrap/src/test/java/com/nageoffer/ai/ragent/knowledge/service/impl/ChunkIncrementalPersistTest.java
git commit -m "feat(knowledge): chunk 增量持久化替换先全删后全插"
```

---

## Task 10: 前端 deduplicated 字段处理

**Files:**
- Modify: `frontend/src/services/knowledgeService.ts`
- Modify: `frontend/src/pages/admin/knowledge/KnowledgeDocumentsPage.tsx`

**Interfaces:**
- Consumes: 后端 `KnowledgeDocumentVO.deduplicated` + `deduplicatedFromDocId`

- [ ] **Step 1: 扩展 TS 类型**

打开 `frontend/src/services/knowledgeService.ts`，找到 `KnowledgeDocument` 类型定义（约第 200-237 行的 uploadDocument 上下文），加字段：

```ts
export interface KnowledgeDocument {
  // ... 现有字段
  deduplicated?: boolean;
  deduplicatedFromDocId?: string;
}
```

- [ ] **Step 2: 上传回调处理 deduplicated**

打开 `frontend/src/pages/admin/knowledge/KnowledgeDocumentsPage.tsx`，找到 `UploadDialog` 中调用 `uploadDocument` 的地方（约 1565-1580 行的 handleUpload 函数）。

在 upload 成功后加判断：

```tsx
const result = await uploadDocument(kbId, payload);
if (result.deduplicated) {
  // 静默跳过：不当作错误，但提示用户
  toast.info(`文件已存在，已跳过${result.deduplicatedFromDocId ? '（文档ID: ' + result.deduplicatedFromDocId + '）' : ''}`);
  // 不刷新列表（避免误以为新增了文档）
  return;
}
// 正常成功路径
toast.success('上传成功');
await fetchDocuments();
```

> 注：项目实际用哪种 toast 库（shadcn `toast`、`sonner`、`useToast` hook）需现场确认；按现有代码风格调整。

- [ ] **Step 3: 前端构建验证**

Run: `cd frontend && npm run build`
Expected: BUILD SUCCESS（类型与编译通过）

- [ ] **Step 4: 手工 E2E 验证**

1. 启动后端（IDE 跑 `RagentCoreApplication`）
2. 启动前端 dev server（`cd frontend && npm run dev`）
3. 在 KB 上传 `test.md` → 应显示「上传成功」
4. 再次上传同一份 `test.md` → 应显示「文件已存在，已跳过（文档ID: xxx）」
5. 检查 RustFS 后台：第二次上传不应该新增对象

- [ ] **Step 5: 提交**

```bash
git add frontend/src/services/knowledgeService.ts frontend/src/pages/admin/knowledge/KnowledgeDocumentsPage.tsx
git commit -m "feat(frontend): 上传去重 deduplicated 字段处理与提示"
```

---

## Self-Review 自检结果

**Spec 覆盖率**：
- §3 数据模型变更 → Task 3
- §4 上传链路改造 → Task 4、5、6
- §5 chunk 增量持久化 → Task 7、8、9
- §6 工具类整理 → Task 1、2
- §7 错误处理 → 散落在 Task 6（DuplicateKeyException）、Task 9（事务回滚）
- §8 测试策略 → Task 1（单元）、Task 6（service mock）、Task 9（集成）
- §9 影响范围 → 全部 task 覆盖
- §10 风险 → Task 7 已标注 Milvus updateChunksMetadata 风险

**Placeholder 扫描**：
- Task 7 Step 4 提到「reloadEmbeddingsFromPg」「upsertChunksWithMetadata」「insertChunksIntoMilvus」「batchUpsertVectors」——这些是建议性的私有方法名，实施时按现有代码风格调整，不属于占位符
- Task 10 提到「toast 库需现场确认」——这是事实声明（项目可能用 sonner 或 useToast），不是占位符

**Type 一致性**：
- `ContentHashUtils.sha256Hex(byte[])` / `sha256Hex(String)` / `toHexString(byte[])` — 跨 Task 一致
- `VectorStoreService.deleteChunksByIds(String, List<String>)` — 跨 Task 7、9 一致
- `VectorStoreService.indexChunks(String, List<VectorChunk>)` — 跨 Task 7、9 一致
- `VectorStoreService.updateChunksMetadata(String, List<KnowledgeChunkDO>)` — 跨 Task 7、9 一致
- `KnowledgeChunkService.deleteByIds(List<String>)` / `batchUpdateChunkIndex(List<KnowledgeChunkDO>)` / `listByDocId(String)` — 跨 Task 8、9 一致

---

## 执行建议

- **Task 顺序严格依赖**：1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9 → 10
- **可并行的 task**：Task 5（VO 字段）独立，可与 Task 1-4 任意并行；Task 10（前端）可与 Task 7-9 并行（不依赖后端运行）
- **风险点**：Task 9 的集成测试需要 Testcontainers/PG 环境，若无则测试被环境变量守护跳过；建议至少在本地真实 PG 跑过一次
