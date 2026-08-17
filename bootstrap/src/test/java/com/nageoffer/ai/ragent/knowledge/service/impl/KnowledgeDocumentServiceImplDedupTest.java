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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nageoffer.ai.ragent.audit.support.BizChangeLogContext;
import com.nageoffer.ai.ragent.core.chunk.ChunkEmbeddingService;
import com.nageoffer.ai.ragent.core.chunk.StructuredChunkingService;
import com.nageoffer.ai.ragent.core.parser.DocumentParserSelector;
import com.nageoffer.ai.ragent.framework.mq.producer.MessageQueueProducer;
import com.nageoffer.ai.ragent.ingestion.dao.mapper.IngestionPipelineMapper;
import com.nageoffer.ai.ragent.ingestion.engine.IngestionEngine;
import com.nageoffer.ai.ragent.ingestion.service.IngestionPipelineService;
import com.nageoffer.ai.ragent.knowledge.config.KnowledgeScheduleProperties;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeDocumentUploadRequest;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentVO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentChunkLogMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.knowledge.handler.RemoteFileFetcher;
import com.nageoffer.ai.ragent.knowledge.schedule.CronScheduleHelper;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeDocumentScheduleService;
import com.nageoffer.ai.ragent.rag.core.vector.VectorStoreService;
import com.nageoffer.ai.ragent.rag.dto.StoredFileDTO;
import com.nageoffer.ai.ragent.rag.service.FileStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.multipart.MultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * upload 文档去重单元测试（mock 依赖）
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeDocumentServiceImplDedupTest {

    @Mock
    private KnowledgeBaseMapper knowledgeBaseMapper;
    @Mock
    private KnowledgeDocumentMapper documentMapper;
    @Mock
    private FileStorageService fileStorageService;
    @Mock
    private DocumentParserSelector parserSelector;
    @Mock
    private BizChangeLogContext bizChangeLogContext;
    @Mock
    private IngestionPipelineService ingestionPipelineService;

    private KnowledgeDocumentServiceImpl service;

    private static final byte[] FILE_BYTES = "hello world".getBytes();
    private static final String DOC_HASH =
            "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9";

    @BeforeEach
    void setUp() {
        // 手动构造：仅 upload 链路触达的依赖用真实 mock，其余传 mock 占位
        service = new KnowledgeDocumentServiceImpl(
                knowledgeBaseMapper,
                documentMapper,
                parserSelector,
                mock(StructuredChunkingService.class),
                fileStorageService,
                mock(VectorStoreService.class),
                mock(com.nageoffer.ai.ragent.knowledge.service.KnowledgeChunkService.class),
                new ObjectMapper(),
                mock(KnowledgeDocumentScheduleService.class),
                ingestionPipelineService,
                mock(IngestionPipelineMapper.class),
                mock(IngestionEngine.class),
                mock(ChunkEmbeddingService.class),
                mock(KnowledgeDocumentChunkLogMapper.class),
                mock(KnowledgeChunkMapper.class),
                mock(TransactionOperations.class),
                mock(MessageQueueProducer.class),
                new KnowledgeScheduleProperties(),
                mock(RemoteFileFetcher.class),
                bizChangeLogContext
        );

        KnowledgeBaseDO kb = new KnowledgeBaseDO();
        kb.setId("kb1");
        kb.setCollectionName("coll1");
        when(knowledgeBaseMapper.selectById("kb1")).thenReturn(kb);
        when(parserSelector.selectByMimeType(anyString()))
                .thenReturn(mock(com.nageoffer.ai.ragent.core.parser.DocumentParser.class));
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
    void upload_hashHit_returnsDeduplicatedVO_andSkipsStorage() {
        KnowledgeDocumentDO existing = KnowledgeDocumentDO.builder()
                .id("doc_existing").kbId("kb1").documentHash(DOC_HASH).build();
        when(documentMapper.selectByKbAndHash("kb1", DOC_HASH)).thenReturn(existing);

        KnowledgeDocumentVO vo = service.upload("kb1", fileRequest(), mockFile());

        assertThat(vo.isDeduplicated()).isTrue();
        assertThat(vo.getDeduplicatedFromDocId()).isEqualTo("doc_existing");
        verifyNoInteractions(fileStorageService);
        verify(documentMapper, never()).insert(any(KnowledgeDocumentDO.class));
    }

    @Test
    void upload_hashMiss_proceedsToInsert() {
        when(documentMapper.selectByKbAndHash(eq("kb1"), anyString())).thenReturn(null);
        when(fileStorageService.upload(anyString(), any(MultipartFile.class)))
                .thenReturn(StoredFileDTO.builder()
                        .url("rustfs://t.txt").originalFilename("t.txt")
                        .detectedType("text").mimeType("text/plain").size((long) FILE_BYTES.length)
                        .build());
        when(documentMapper.insert(any(KnowledgeDocumentDO.class))).thenAnswer(inv -> {
            KnowledgeDocumentDO d = inv.getArgument(0);
            d.setId("doc_new");
            return 1;
        });

        KnowledgeDocumentVO vo = service.upload("kb1", fileRequest(), mockFile());

        assertThat(vo.isDeduplicated()).isFalse();
        assertThat(vo.getId()).isEqualTo("doc_new");
        verify(documentMapper, times(1)).insert(any(KnowledgeDocumentDO.class));
    }

    @Test
    void upload_duplicateKeyException_recoversStorage_andReturnsExisting() {
        when(documentMapper.selectByKbAndHash(eq("kb1"), anyString()))
                .thenReturn(null)
                .thenReturn(KnowledgeDocumentDO.builder().id("doc_racer").kbId("kb1").build());
        when(fileStorageService.upload(anyString(), any(MultipartFile.class)))
                .thenReturn(StoredFileDTO.builder()
                        .url("rustfs://t.txt").originalFilename("t.txt")
                        .detectedType("text").mimeType("text/plain").size((long) FILE_BYTES.length)
                        .build());
        when(documentMapper.insert(any(KnowledgeDocumentDO.class)))
                .thenThrow(new DuplicateKeyException("uk_kb_doc_hash"));

        KnowledgeDocumentVO vo = service.upload("kb1", fileRequest(), mockFile());

        assertThat(vo.isDeduplicated()).isTrue();
        assertThat(vo.getDeduplicatedFromDocId()).isEqualTo("doc_racer");
        verify(fileStorageService, times(1)).deleteByUrl(anyString());
    }
}
