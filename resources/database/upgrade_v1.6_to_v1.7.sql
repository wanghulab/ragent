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
