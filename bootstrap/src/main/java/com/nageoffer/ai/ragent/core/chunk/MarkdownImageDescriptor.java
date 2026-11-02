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

package com.nageoffer.ai.ragent.core.chunk;

import com.nageoffer.ai.ragent.core.parser.image.ImageParseProperties;
import com.nageoffer.ai.ragent.infra.vlm.VlmService;
import com.nageoffer.ai.ragent.rag.dto.StoredFileDTO;
import com.nageoffer.ai.ragent.rag.service.FileStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class MarkdownImageDescriptor {

    private final VlmService vlmService;
    private final ImageParseProperties properties;
    private final FileStorageService fileStorageService;

    private static final Pattern IMAGE_LINK_PATTERN = Pattern.compile(
            "!\\[([^\\]]*)\\]\\(([^)]+)\\)"
    );

    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final Map<String, String> descriptionCache = new ConcurrentHashMap<>();

    private final Map<String, String> uploadCache = new ConcurrentHashMap<>();

    public void enrichImageDescriptions(List<VectorChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }

        for (VectorChunk chunk : chunks) {
            String content = chunk.getContent();
            if (content == null || !content.contains("![")) {
                continue;
            }

            Matcher matcher = IMAGE_LINK_PATTERN.matcher(content);
            StringBuffer enriched = new StringBuffer();
            boolean hasImage = false;

            while (matcher.find()) {
                hasImage = true;
                String altText = matcher.group(1);
                String imageUrl = matcher.group(2);

                String description = resolveDescription(imageUrl);
                String internalUrl = uploadCache.get(imageUrl);

                String replacement;
                if (description != null && !description.isBlank()) {
                    if (internalUrl != null) {
                        replacement = "![" + altText + "](" + internalUrl + ")\n[图片描述：" + description + "]";
                    } else {
                        replacement = matcher.group(0) + "\n[图片描述：" + description + "]";
                    }
                } else if (internalUrl != null) {
                    replacement = "![" + altText + "](" + internalUrl + ")";
                } else {
                    replacement = matcher.group(0);
                }
                matcher.appendReplacement(enriched, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(enriched);

            if (hasImage) {
                String newContent = enriched.toString();
                chunk.setContent(newContent);
                if (chunk.getEmbeddingText() != null && !chunk.getEmbeddingText().isBlank()) {
                    chunk.setEmbeddingText(enrichedImageInEmbeddingText(chunk.getEmbeddingText()));
                }
            }
        }
    }

    private String enrichedImageInEmbeddingText(String embeddingText) {
        Matcher matcher = IMAGE_LINK_PATTERN.matcher(embeddingText);
        StringBuffer enriched = new StringBuffer();

        while (matcher.find()) {
            String imageUrl = matcher.group(2);
            String description = resolveDescription(imageUrl);
            String internalUrl = uploadCache.get(imageUrl);
            if (description != null && !description.isBlank()) {
                String replacement;
                if (internalUrl != null) {
                    replacement = "![" + matcher.group(1) + "](" + internalUrl + ") [图片描述：" + description + "]";
                } else {
                    replacement = matcher.group(0) + " [图片描述：" + description + "]";
                }
                matcher.appendReplacement(enriched, Matcher.quoteReplacement(replacement));
            } else if (internalUrl != null) {
                String replacement = "![" + matcher.group(1) + "](" + internalUrl + ")";
                matcher.appendReplacement(enriched, Matcher.quoteReplacement(replacement));
            } else {
                matcher.appendReplacement(enriched, Matcher.quoteReplacement(matcher.group(0)));
            }
        }
        matcher.appendTail(enriched);
        return enriched.toString();
    }

    private String resolveDescription(String imageUrl) {
        return descriptionCache.computeIfAbsent(imageUrl, this::fetchAndDescribe);
    }

    private String fetchAndDescribe(String imageUrl) {
        try {
            byte[] imageBytes = downloadImage(imageUrl);
            if (imageBytes == null || imageBytes.length == 0) {
                log.warn("下载图片失败或内容为空: {}", imageUrl);
                return null;
            }

            uploadToAsset(imageBytes, imageUrl);

            String mime = guessMimeFromUrl(imageUrl);
            String description = vlmService.describeImage(
                    imageBytes, mime, properties.getDescriptionPrompt(), properties.getMaxOutputTokens());
            if (description != null && !description.isBlank()) {
                log.info("VLM图生文完成: url={}, descChars={}", imageUrl, description.length());
            }
            return description;
        } catch (Exception e) {
            log.warn("VLM图生文失败，跳过该图片: url={}, error={}", imageUrl, e.getMessage());
            return null;
        }
    }

    private void uploadToAsset(byte[] imageBytes, String imageUrl) {
        uploadCache.computeIfAbsent(imageUrl, url -> {
            try {
                String mime = guessMimeFromUrl(url);
                String ext = extFromMime(mime);
                String filename = "assets/chunk-images/" + UUID.randomUUID() + "." + ext;
                StoredFileDTO stored = fileStorageService.uploadAsset(imageBytes, filename, mime);
                String publicUrl = fileStorageService.getPublicUrl(stored.getUrl());
                log.info("图片上传资产桶成功: extUrl={}, internalUrl={}", url, publicUrl);
                return publicUrl;
            } catch (Exception e) {
                log.warn("上传图片到资产桶失败: url={}, error={}", url, e.getMessage());
                return null;
            }
        });
    }

    private static String extFromMime(String mime) {
        if (mime == null) {
            return "png";
        }
        return switch (mime.toLowerCase()) {
            case "image/jpeg", "image/jpg" -> "jpg";
            case "image/svg+xml" -> "svg";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            case "image/bmp" -> "bmp";
            default -> "png";
        };
    }

    private byte[] downloadImage(String imageUrl) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(imageUrl))
                    .timeout(DOWNLOAD_TIMEOUT)
                    .GET()
                    .build();

            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return response.body();
            }
            log.warn("下载图片HTTP状态异常: url={}, status={}", imageUrl, response.statusCode());
            return null;
        } catch (Exception e) {
            log.warn("下载图片异常: url={}, error={}", imageUrl, e.getMessage());
            return null;
        }
    }

    private static String guessMimeFromUrl(String url) {
        if (url == null) {
            return "image/png";
        }
        String lower = url.toLowerCase();
        if (lower.contains(".jpg") || lower.contains(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.contains(".svg")) {
            return "image/svg+xml";
        }
        if (lower.contains(".gif")) {
            return "image/gif";
        }
        if (lower.contains(".webp")) {
            return "image/webp";
        }
        return "image/png";
    }
}