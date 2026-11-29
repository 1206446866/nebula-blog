package com.nebula.api.pythonai;

import java.util.List;

/** 启用后供 Java 内部使用的 Python 辅助服务。 */
public interface PythonAiService {
    String EMBEDDING_MODEL = "mock-feature-hash-v1";
    int EMBEDDING_DIMENSIONS = 128;
    int MAX_EMBEDDING_TEXTS = 16;
    int MAX_EMBEDDING_CHARACTERS = 360_000;

    /**
     * 检查 Python 辅助服务是否能完成凭据校验和 JSON 响应。
     * @return 服务名称与健康状态
     * @throws PythonAiException 调用超时、鉴权失败或返回无效响应时
     */
    Health health();

    /**
     * 使用 Python 整理文本编码与空白，仅供已确认可以传递的素材使用。
     * @param text 非空、最多 6000 个 Unicode 码点的文字
     * @return 整理后的文本、字符数和 Mock 标识
     * @throws IllegalArgumentException 文本无效时
     * @throws PythonAiException 调用超时、鉴权失败或返回无效响应时
     */
    NormalizedText normalize(String text);

    /**
     * 将已确认可以传递的 Markdown 切为知识片段，并核对响应的内容版本和片段范围。
     * @param request 原始正文、文章编号、正文版本和切分参数
     * @return 经过协议验证的知识文档
     * @throws PythonAiException 服务不可用、正文版本错误或响应不合法时
     */
    MarkdownKnowledge.Document chunkMarkdown(MarkdownKnowledge.Request request);

    /**
     * 批量向量化已确认可传递的文章片段或检索文本，返回顺序与输入一致。
     * @param texts 1 至 16 段非空文本，合计最多 36 万个 Unicode 码点
     * @return 带模型标识的 128 维 Mock 单位向量
     * @throws IllegalArgumentException 输入违反批量约束时
     * @throws PythonAiException 服务不可用或返回不兼容向量时
     */
    EmbeddingBatch embed(List<String> texts);

    record Health(String status, String service) {}

    record NormalizedText(String provider, String text, Integer characterCount) {}

    record EmbeddingBatch(String provider, String model, int dimensions, List<List<Double>> vectors) {
        public EmbeddingBatch {
            if (vectors != null) vectors = vectors.stream().map(List::copyOf).toList();
        }
    }
}
