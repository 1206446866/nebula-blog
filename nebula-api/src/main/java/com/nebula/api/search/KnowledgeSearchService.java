package com.nebula.api.search;

import java.util.List;

/** 面向已发布文章的内部知识写入与检索入口。 */
public interface KnowledgeSearchService {
    /**
     * 抽取当前已发布正文、批量向量化并写入独立索引。
     * @param articleId 已发布文章编号
     * @return 本轮成功写入的片段数
     */
    int indexPublishedArticle(long articleId);

    /**
     * 检索相似片段，在返回正文前批量确认文章仍发布且版本相同。
     * @param query 非空检索文本，最多 2000 个 Unicode 码点
     * @param topK 返回上限，取值 1 至 20
     * @return 按余弦相似度排列的有效片段，候选失效时可能少于 topK
     */
    List<Hit> search(String query, int topK);

    record Hit(long articleId, String contentVersion, String chunkId, int chunkIndex, String content,
               List<String> headingPath, int startLine, int endLine, double similarity) {
        public Hit {
            headingPath = List.copyOf(headingPath);
        }
    }
}
