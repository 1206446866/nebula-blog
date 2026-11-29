package com.nebula.api.pythonai;

/** 供 Java 内部处理公开文章知识素材。 */
public interface ArticleKnowledgeService {
    /**
     * 读取已发布正文并调用 Python 生成知识片段；处理期间文章变化时拒绝返回旧片段。
     * @param articleId 已发布文章编号
     * @param chunkSize 正文片段目标字符数，取值 256 至 4096
     * @param overlap 相邻正文片段重叠字符数，最多 512 且不超过片段长度的一半
     * @return 含版本标识、章节和原文行范围的知识文档
     * @throws PythonAiException Python 不可用、响应不匹配或正文已变化时
     */
    MarkdownKnowledge.Document preparePublishedArticle(long articleId, int chunkSize, int overlap);
}
