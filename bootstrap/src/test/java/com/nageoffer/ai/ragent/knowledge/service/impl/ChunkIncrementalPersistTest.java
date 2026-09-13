/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.knowledge.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.audit.support.BizChangeLogContext;
import com.nageoffer.ai.ragent.core.chunk.ChunkEmbeddingService;
import com.nageoffer.ai.ragent.core.chunk.StructuredChunkingService;
import com.nageoffer.ai.ragent.core.chunk.VectorChunk;
import com.nageoffer.ai.ragent.core.parser.DocumentParserSelector;
import com.nageoffer.ai.ragent.framework.mq.producer.MessageQueueProducer;
import com.nageoffer.ai.ragent.framework.util.ContentHashUtils;
import com.nageoffer.ai.ragent.ingestion.dao.mapper.IngestionPipelineMapper;
import com.nageoffer.ai.ragent.ingestion.engine.IngestionEngine;
import com.nageoffer.ai.ragent.ingestion.service.IngestionPipelineService;
import com.nageoffer.ai.ragent.knowledge.config.KnowledgeScheduleProperties;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkCreateRequest;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentChunkLogMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.knowledge.handler.RemoteFileFetcher;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeChunkService;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeDocumentScheduleService;
import com.nageoffer.ai.ragent.rag.core.vector.VectorStoreService;
import com.nageoffer.ai.ragent.rag.service.FileStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * persistChunksIncrementally 增量持久化 diff 算法单元测试（mock 依赖）
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ChunkIncrementalPersistTest {

    @Mock
    private KnowledgeChunkService knowledgeChunkService;
    @Mock
    private VectorStoreService vectorStoreService;
    @Mock
    private KnowledgeDocumentMapper documentMapper;
    @Mock
    private KnowledgeBaseMapper knowledgeBaseMapper;
    @Mock
    private ChunkEmbeddingService chunkEmbeddingService;
    @Mock
    private TransactionOperations transactionOperations;

    private KnowledgeDocumentServiceImpl service;

    private static final String KB_ID = "kb1";
    private static final String DOC_ID = "doc1";
    private static final String COLLECTION = "coll1";

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        // 纯单测环境下 LambdaUpdateWrapper 需要 TableInfo 缓存，手动初始化
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                KnowledgeDocumentDO.class);
    }

    @BeforeEach
    void setUp() {
        service = new KnowledgeDocumentServiceImpl(
                knowledgeBaseMapper,
                documentMapper,
                mock(DocumentParserSelector.class),
                mock(StructuredChunkingService.class),
                mock(FileStorageService.class),
                vectorStoreService,
                knowledgeChunkService,
                new ObjectMapper(),
                mock(KnowledgeDocumentScheduleService.class),
                mock(IngestionPipelineService.class),
                mock(IngestionPipelineMapper.class),
                mock(IngestionEngine.class),
                chunkEmbeddingService,
                mock(KnowledgeDocumentChunkLogMapper.class),
                mock(KnowledgeChunkMapper.class),
                transactionOperations,
                mock(MessageQueueProducer.class),
                new KnowledgeScheduleProperties(),
                mock(RemoteFileFetcher.class),
                mock(BizChangeLogContext.class)
        );

        KnowledgeBaseDO kb = new KnowledgeBaseDO();
        kb.setId(KB_ID);
        kb.setCollectionName(COLLECTION);
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb);

        // 直接执行事务回调，便于断言内部逻辑
        when(transactionOperations.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0, TransactionCallback.class);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
    }

    private KnowledgeDocumentDO doc() {
        return KnowledgeDocumentDO.builder().id(DOC_ID).kbId(KB_ID).build();
    }

    private KnowledgeChunkDO oldChunk(String id, String content, int index) {
        return KnowledgeChunkDO.builder()
                .id(id).kbId(KB_ID).docId(DOC_ID)
                .chunkIndex(index).content(content)
                .contentHash(ContentHashUtils.sha256Hex(content))
                .enabled(1).build();
    }

    private VectorChunk newChunk(String content, int index) {
        return VectorChunk.builder().content(content).index(index).build();
    }

    @Test
    void unchangedDoc_rerun_producesNoOps() {
        when(knowledgeChunkService.listDOByDocId(DOC_ID)).thenReturn(List.of(
                oldChunk("A", "alpha", 0), oldChunk("B", "beta", 1), oldChunk("C", "gamma", 2)));

        int count = service.persistChunksIncrementally(COLLECTION, doc(),
                List.of(newChunk("alpha", 0), newChunk("beta", 1), newChunk("gamma", 2))).chunkCount();

        assertThat(count).isEqualTo(3);
        verify(chunkEmbeddingService, never()).embed(anyList(), anyString());
        verify(knowledgeChunkService, never()).batchCreate(anyString(), anyList());
        verify(knowledgeChunkService, never()).deleteByIds(anyList());
        verify(knowledgeChunkService, never()).batchUpdateChunkIndex(anyList());
        verify(vectorStoreService, never()).deleteChunksByIds(anyString(), anyList());
        verify(vectorStoreService, never()).indexChunks(anyString(), anyString(), anyList());
        verify(vectorStoreService, never()).updateChunksMetadata(anyString(), anyList());
    }

    @Test
    void middleChunkModified_onlyThatOneIsInsertedRestReused() {
        when(knowledgeChunkService.listDOByDocId(DOC_ID)).thenReturn(List.of(
                oldChunk("A", "alpha", 0), oldChunk("B", "beta", 1), oldChunk("C", "gamma", 2)));

        int count = service.persistChunksIncrementally(COLLECTION, doc(),
                List.of(newChunk("alpha", 0), newChunk("beta2", 1), newChunk("gamma", 2))).chunkCount();

        assertThat(count).isEqualTo(3);
        // 仅 beta2 走 embed + insert
        verify(chunkEmbeddingService, times(1)).embed(anyList(), any());
        ArgumentCaptor<List<KnowledgeChunkCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeChunkService).batchCreate(eq(DOC_ID), captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        assertThat(captor.getValue().get(0).getContent()).isEqualTo("beta2");
        assertThat(captor.getValue().get(0).getIndex()).isEqualTo(1);
        // 仅 B 被删除（PG + 向量库）
        verify(knowledgeChunkService).deleteByIds(List.of("B"));
        verify(vectorStoreService).deleteChunksByIds(COLLECTION, List.of("B"));
        verify(vectorStoreService).indexChunks(eq(COLLECTION), eq(DOC_ID), anyList());
        // A/C 复用且 index 未漂移，无 metadata 更新
        verify(knowledgeChunkService, never()).batchUpdateChunkIndex(anyList());
    }

    @Test
    void completelyDifferentDoc_fallsBackToFullRebuild() {
        when(knowledgeChunkService.listDOByDocId(DOC_ID)).thenReturn(List.of(
                oldChunk("A", "alpha", 0), oldChunk("B", "beta", 1), oldChunk("C", "gamma", 2)));

        int count = service.persistChunksIncrementally(COLLECTION, doc(),
                List.of(newChunk("x", 0), newChunk("y", 1), newChunk("z", 2))).chunkCount();

        assertThat(count).isEqualTo(3);
        verify(knowledgeChunkService).deleteByIds(List.of("A", "B", "C"));
        verify(vectorStoreService).deleteChunksByIds(COLLECTION, List.of("A", "B", "C"));
        ArgumentCaptor<List<KnowledgeChunkCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeChunkService).batchCreate(eq(DOC_ID), captor.capture());
        assertThat(captor.getValue()).hasSize(3);
    }

    @Test
    void middleInsertion_chunkIndexShifts_onlyMetadataUpdatedForReused() {
        when(knowledgeChunkService.listDOByDocId(DOC_ID)).thenReturn(List.of(
                oldChunk("A", "alpha", 0), oldChunk("B", "beta", 1), oldChunk("C", "gamma", 2)));

        int count = service.persistChunksIncrementally(COLLECTION, doc(),
                List.of(newChunk("alpha", 0), newChunk("x", 1), newChunk("beta", 2), newChunk("gamma", 3))).chunkCount();

        assertThat(count).isEqualTo(4);
        // 新增仅 x
        ArgumentCaptor<List<KnowledgeChunkCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeChunkService).batchCreate(eq(DOC_ID), captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        assertThat(captor.getValue().get(0).getContent()).isEqualTo("x");
        assertThat(captor.getValue().get(0).getIndex()).isEqualTo(1);
        // B 1→2、C 2→3 漂移，A 0→0 不动
        ArgumentCaptor<List<KnowledgeChunkDO>> metaCaptor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeChunkService).batchUpdateChunkIndex(metaCaptor.capture());
        assertThat(metaCaptor.getValue())
                .extracting(KnowledgeChunkDO::getId, KnowledgeChunkDO::getChunkIndex)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("B", 2),
                        org.assertj.core.groups.Tuple.tuple("C", 3));
        verify(vectorStoreService).updateChunksMetadata(eq(COLLECTION), anyList());
    }

    @Test
    void sameDocDuplicateHash_modifyingOneDoesNotAffectOther() {
        // 同 doc 内两个相同内容 chunk：id=A@0、id=B@1；修改第一个章节 → [X'@0, X@1]
        when(knowledgeChunkService.listDOByDocId(DOC_ID)).thenReturn(List.of(
                oldChunk("A", "same", 0), oldChunk("B", "same", 1)));

        int count = service.persistChunksIncrementally(COLLECTION, doc(),
                List.of(newChunk("changed", 0), newChunk("same", 1))).chunkCount();

        assertThat(count).isEqualTo(2);
        // i=1 命中 FIFO pop id=A 复用；id=B 未被 pop → 删除
        verify(knowledgeChunkService).deleteByIds(List.of("B"));
        // changed 走 insert + embed
        ArgumentCaptor<List<KnowledgeChunkCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeChunkService).batchCreate(eq(DOC_ID), captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        assertThat(captor.getValue().get(0).getContent()).isEqualTo("changed");
        assertThat(captor.getValue().get(0).getIndex()).isEqualTo(0);
        // 复用的 A 漂移 0→1
        ArgumentCaptor<List<KnowledgeChunkDO>> metaCaptor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeChunkService).batchUpdateChunkIndex(metaCaptor.capture());
        assertThat(metaCaptor.getValue())
                .extracting(KnowledgeChunkDO::getId, KnowledgeChunkDO::getChunkIndex)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("A", 1));
    }

    @Test
    void sameDocDuplicateHash_bothUnchanged_bothReused() {
        when(knowledgeChunkService.listDOByDocId(DOC_ID)).thenReturn(List.of(
                oldChunk("A", "same", 0), oldChunk("B", "same", 1)));

        int count = service.persistChunksIncrementally(COLLECTION, doc(),
                List.of(newChunk("same", 0), newChunk("same", 1))).chunkCount();

        assertThat(count).isEqualTo(2);
        verify(knowledgeChunkService, never()).deleteByIds(anyList());
        verify(knowledgeChunkService, never()).batchCreate(anyString(), anyList());
        verify(chunkEmbeddingService, never()).embed(anyList(), any());
        verify(knowledgeChunkService, never()).batchUpdateChunkIndex(anyList());
    }
}