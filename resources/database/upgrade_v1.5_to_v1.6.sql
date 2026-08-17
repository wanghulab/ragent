-- ragent v1.5 -> v1.6 升级脚本
-- 1. 文档表增加 document_hash 字段（文件内容SHA-256，上传去重）
-- 2. chunk 表增加 content_hash 索引（增量分块去重）

ALTER TABLE t_knowledge_document ADD COLUMN IF NOT EXISTS document_hash VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_document_hash ON t_knowledge_document (document_hash);
COMMENT ON COLUMN t_knowledge_document.document_hash IS '文件内容SHA-256哈希，用于上传去重';

CREATE INDEX IF NOT EXISTS idx_chunk_content_hash ON t_knowledge_chunk (content_hash);