package com.nebula.api.pythonai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/** Java 与 Python 共用的文档切分协议。 */
public final class MarkdownKnowledge {
    static final int MAX_MARKDOWN = 120_000;
    static final int MAX_CHUNKS = 512;
    static final String PROCESSING_VERSION = "markdown-chunks-v1";
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");

    private MarkdownKnowledge() {}

    /**
     * 计算原始 Markdown 的 UTF-8 SHA-256，供切分、索引和回查复用。
     * @param markdown 文章原始正文
     * @return 小写十六进制正文版本
     */
    public static String contentVersion(String markdown) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(markdown.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法计算文章内容版本", failure);
        }
    }

    public record Request(long articleId, String contentVersion, String markdown, int chunkSize, int overlap) {
        public Request {
            if (articleId <= 0 || contentVersion == null || !SHA256.matcher(contentVersion).matches()
                    || markdown == null || markdown.codePointCount(0, markdown.length()) > MAX_MARKDOWN
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(markdown)
                    || chunkSize < 256 || chunkSize > 4096 || overlap < 0 || overlap > 512 || overlap > chunkSize / 2) {
                throw new IllegalArgumentException("文章正文或切分参数有误");
            }
        }

        /** 按传输前的原始 UTF-8 正文计算内容版本，保留原有换行。 */
        public static Request forArticle(long articleId, String markdown, int chunkSize, int overlap) {
            if (markdown == null || markdown.length() > 2 * MAX_MARKDOWN) {
                throw new IllegalArgumentException("文章正文或切分参数有误");
            }
            return new Request(articleId, MarkdownKnowledge.contentVersion(markdown), markdown, chunkSize, overlap);
        }
    }

    public record Document(long articleId, String contentVersion, String processingVersion, int chunkSize, int overlap,
                           List<Chunk> chunks) {
        public Document {
            if (chunks != null) chunks = List.copyOf(chunks);
        }
    }

    public record Chunk(Integer index, String kind, List<String> headings, String text,
                        int startLine, int endLine, Boolean oversized) {
        public Chunk {
            if (headings != null) headings = List.copyOf(headings);
        }
    }
}
