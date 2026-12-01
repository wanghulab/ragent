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

package com.nageoffer.ai.ragent.ingestion.strategy.fetcher;

import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import com.nageoffer.ai.ragent.ingestion.domain.context.DocumentSource;
import com.nageoffer.ai.ragent.ingestion.domain.enums.SourceType;
import com.nageoffer.ai.ragent.core.parser.mime.MimeTypeDetector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 本地文件获取器
 * <p>
 * 支持从本地文件系统读取单个文档；目录导入由任务层（IngestionTaskServiceImpl）展开为单文件任务后逐个调用本获取器。
 * 可通过 rag.ingestion.local-file.allowed-roots 配置允许访问的根目录白名单（逗号分隔），留空表示不限制。
 */
@Slf4j
@Component
public class LocalFileFetcher implements DocumentFetcher {

    /**
     * 与解析器（Tika / Markdown / CSV / Excel / 图片）匹配的可导入扩展名
     */
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(
            "pdf", "doc", "docx", "ppt", "pptx", "html", "htm",
            "md", "markdown", "txt", "csv", "xls", "xlsx",
            "png", "jpg", "jpeg");

    /**
     * 允许访问的本地根目录白名单，多个以逗号分隔；为空则不限制
     */
    @Value("${rag.ingestion.local-file.allowed-roots:}")
    private String allowedRoots;

    @Override
    public SourceType supportedType() {
        return SourceType.FILE;
    }

    @Override
    public FetchResult fetch(DocumentSource source) {
        String location = source.getLocation();
        if (!StringUtils.hasText(location)) {
            throw new ServiceException("文件路径不能为空");
        }
        Path path = resolveReadableFile(location);
        try {
            byte[] bytes = Files.readAllBytes(path);
            String fileName = StringUtils.hasText(source.getFileName())
                    ? source.getFileName()
                    : path.getFileName().toString();
            String mimeType = MimeTypeDetector.detect(bytes, fileName);
            return new FetchResult(bytes, mimeType, fileName);
        } catch (IOException e) {
            throw new ServiceException("读取本地文件失败: " + path + " - " + e.getMessage());
        }
    }

    /**
     * 判断给定位置是否为本地目录（供任务层决定是否展开）
     */
    public static boolean isDirectory(String location) {
        return StringUtils.hasText(location) && Files.isDirectory(Path.of(location));
    }

    /**
     * 递归列出目录下所有受支持的文档文件（按路径名排序，保证导入顺序稳定）
     */
    public static List<Path> listDocumentFiles(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk
                    .filter(Files::isRegularFile)
                    .filter(LocalFileFetcher::isSupportedDocument)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new ServiceException("遍历目录失败: " + dir + " - " + e.getMessage());
        }
    }

    private static boolean isSupportedDocument(Path file) {
        String name = file.getFileName().toString();
        int idx = name.lastIndexOf('.');
        if (idx < 0 || idx == name.length() - 1) {
            return false;
        }
        return SUPPORTED_EXTENSIONS.contains(name.substring(idx + 1).toLowerCase());
    }

    private Path resolveReadableFile(String location) {
        Path path = Path.of(location).toAbsolutePath().normalize();
        validateAllowedRoot(path);
        if (!Files.isReadable(path)) {
            throw new ServiceException("本地文件不存在或不可读: " + path);
        }
        if (Files.isDirectory(path)) {
            throw new ServiceException("目标是目录，应由任务层展开为单文件任务后导入: " + path);
        }
        return path;
    }

    private void validateAllowedRoot(Path path) {
        if (!StringUtils.hasText(allowedRoots)) {
            return;
        }
        for (String root : allowedRoots.split(",")) {
            if (!StringUtils.hasText(root)) {
                continue;
            }
            Path rootPath = Path.of(root.trim()).toAbsolutePath().normalize();
            if (path.startsWith(rootPath)) {
                return;
            }
        }
        throw new ServiceException("本地文件路径不在允许的根目录内: " + path);
    }
}
