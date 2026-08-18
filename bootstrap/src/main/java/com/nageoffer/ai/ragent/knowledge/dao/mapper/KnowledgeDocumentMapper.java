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

    /**
     * 按 KB + doc_name 精确查询未删除文档，用于同文件名校验（更新场景）。
     */
    @Select("SELECT * FROM t_knowledge_document WHERE kb_id = #{kbId} "
            + "AND doc_name = #{docName} AND deleted = 0 LIMIT 1")
    KnowledgeDocumentDO selectByKbAndDocName(@Param("kbId") String kbId,
                                              @Param("docName") String docName);
}