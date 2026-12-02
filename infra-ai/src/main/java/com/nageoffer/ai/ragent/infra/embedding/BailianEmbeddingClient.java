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

package com.nageoffer.ai.ragent.infra.embedding;

import com.nageoffer.ai.ragent.infra.enums.ModelProvider;
import okhttp3.OkHttpClient;
import org.springframework.stereotype.Service;

/**
 * 阿里云百炼 Embedding 客户端
 * <p>
 * 走百炼的 OpenAI 兼容端点（/compatible-mode/v1/embeddings），因此复用通用协议实现。
 * 此前只有 ollama / siliconflow / aihubmix 三个 provider 有客户端，配置里声明的
 * bailian 候选（bge-m3）在运行期根本找不到客户端，任何指向百炼的 embedding 都会失败；
 * 补上这个客户端后，百炼才真正成为一条可用的 embedding 通道。
 */
@Service
public class BailianEmbeddingClient extends AbstractOpenAIStyleEmbeddingClient {

    /**
     * 百炼单次请求最多 25 条文本，取更保守的 10 条：单条文本较长时（本项目分块可达数千字符）
     * 单请求 token 总量容易触顶，批次小一点换稳定
     */
    private static final int MAX_BATCH_SIZE = 10;

    public BailianEmbeddingClient(OkHttpClient syncHttpClient) {
        super(syncHttpClient);
    }

    @Override
    public String provider() {
        return ModelProvider.BAI_LIAN.getId();
    }

    @Override
    protected int maxBatchSize() {
        return MAX_BATCH_SIZE;
    }
}
