-- v1.1.0 261202 向量维度 1536 → 1024
-- 背景：SiliconFlow 无可用 key，百炼 text-embedding-v4 免费额度耗尽，bge-m3 在本账号不可用，
--       实际可用的 text-embedding-v3 只能输出 1024 维，因此向量列同步收窄。
-- 影响：t_knowledge_vector.embedding 由 vector(1536) 改为 vector(1024)。
--       1536 维的旧向量与新的 1024 维向量不在同一空间，无法共存，必须先清空
--       （旧向量对应的 embedding 模型已不可用，无法重算，故直接丢弃）。
-- 注意：换维度等于换向量空间，之后若改回 1536 需要同样的重建动作。

-- 1536 维向量无法转换成 1024 维（不是精度转换，是不同空间），必须先删除
DELETE FROM t_knowledge_vector WHERE vector_dims(embedding) <> 1024;

ALTER TABLE t_knowledge_vector
    ALTER COLUMN embedding TYPE vector(1024);

DROP INDEX IF EXISTS idx_kv_embedding;

CREATE INDEX idx_kv_embedding
    ON t_knowledge_vector USING hnsw (embedding vector_cosine_ops);

COMMENT ON COLUMN t_knowledge_vector.embedding IS '分块向量，维度由 rag.default.dimension 决定（当前 1024，text-embedding-v3）';
