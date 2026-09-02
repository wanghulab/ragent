-- ============================================================
-- V1.1: t_knowledge_chunk 新增 chunk 结构元数据列
-- 支持 outlinePath（章节层级路径）、blockType（块类型）的持久化
-- ============================================================

ALTER TABLE t_knowledge_chunk
    ADD COLUMN IF NOT EXISTS outline_path   JSONB,
    ADD COLUMN IF NOT EXISTS block_type     VARCHAR(16);

COMMENT ON COLUMN t_knowledge_chunk.outline_path IS '章节层级路径，如 ["B2C服务", "订单管理", "订单审核"]';
COMMENT ON COLUMN t_knowledge_chunk.block_type IS '块类型：HEADING / PARAGRAPH / TABLE / IMAGE / CODE / LIST';