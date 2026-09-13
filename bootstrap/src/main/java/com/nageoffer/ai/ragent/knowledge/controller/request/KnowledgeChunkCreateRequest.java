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

package com.nageoffer.ai.ragent.knowledge.controller.request;

import lombok.Data;

/**
 * 知识库 Chunk 创建请求
 */
@Data
public class KnowledgeChunkCreateRequest {

    /**
     * 分块正文内容
     */
    private String content;

    /**
     * 下标
     */
    private Integer index;

    /**
     * 分块 ID
     */
    private String chunkId;

    /**
     * 章节层级路径（JSON 数组字符串），如 ["第3章", "3.2 销售分析"]
     */
    private String outlinePath;

    /**
     * 块类型：HEADING / PARAGRAPH / TABLE / IMAGE / CODE / LIST
     */
    private String blockType;

    /**
     * 内容哈希（SHA-256），由 ChunkPacker 在合并后预计算，输入 = content + outlinePath JSON
     * 为空时由 KnowledgeChunkServiceImpl 回退到 content 单字段哈希
     */
    private String contentHash;
}