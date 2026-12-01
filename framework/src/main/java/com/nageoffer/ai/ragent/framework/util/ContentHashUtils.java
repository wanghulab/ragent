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

package com.nageoffer.ai.ragent.framework.util;

import cn.hutool.crypto.digest.DigestUtil;

import java.nio.charset.StandardCharsets;

/**
 * 统一的 SHA-256 内容哈希工具。
 *
 * <p>项目内所有 hash 计算应统一通过本类，避免散落实现。
 * 底层依赖 Hutool {@link DigestUtil}（项目既有依赖）。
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
        return DigestUtil.sha256Hex(bytes);
    }

    /**
     * 计算字符串（UTF-8）的 SHA-256，返回 64 字符小写 hex 字符串。
     *
     * @param text 待哈希的文本，不能为 null
     * @return 64 字符 hex 字符串
     */
    public static String sha256Hex(String text) {
        return DigestUtil.sha256Hex(text);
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
