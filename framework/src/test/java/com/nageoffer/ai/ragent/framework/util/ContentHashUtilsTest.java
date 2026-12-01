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

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ContentHashUtilsTest {

    /** 已知 SHA-256 向量：空串 */
    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    /** 已知 SHA-256 向量："abc" */
    private static final String ABC_SHA256 =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test
    void sha256Hex_emptyByteArray_returnsKnownHash() {
        assertEquals(EMPTY_SHA256, ContentHashUtils.sha256Hex(new byte[0]));
    }

    @Test
    void sha256Hex_abcBytes_returnsKnownHash() {
        assertEquals(ABC_SHA256, ContentHashUtils.sha256Hex("abc".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void sha256Hex_stringOverload_returnsSameAsBytesOverload() {
        String text = "Hello, 世界！";
        String fromText = ContentHashUtils.sha256Hex(text);
        String fromBytes = ContentHashUtils.sha256Hex(text.getBytes(StandardCharsets.UTF_8));
        assertEquals(fromBytes, fromText);
    }

    @Test
    void sha256Hex_outputLength_is64() {
        String hash = ContentHashUtils.sha256Hex("ragent".getBytes(StandardCharsets.UTF_8));
        assertEquals(64, hash.length());
    }

    @Test
    void toHexString_emptyBytes_returnsEmptyString() {
        assertEquals("", ContentHashUtils.toHexString(new byte[0]));
    }

    @Test
    void toHexString_knownBytes_returnsLowercaseHex() {
        // byte[]{0x00, 0x0f, 0x10, 0xff} -> "000f10ff"
        assertEquals("000f10ff", ContentHashUtils.toHexString(new byte[]{0x00, 0x0f, 0x10, (byte) 0xff}));
    }
}
