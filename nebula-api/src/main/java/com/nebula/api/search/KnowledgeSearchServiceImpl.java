package com.nebula.api.search;

import com.nebula.api.pythonai.ArticleKnowledgeService;
import com.nebula.api.pythonai.EmbeddingProfile;
import com.nebula.api.pythonai.MarkdownKnowledge;
import com.nebula.api.pythonai.PythonAiService;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.common.exception.ResourceLimitException;
import com.nebula.common.security.DatabaseReadBudget;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static com.nebula.api.pythonai.PythonAiService.*;

class KnowledgeSearchServiceImpl implements KnowledgeSearchService {
    private final KnowledgeVectorStore store;
    private final ArticleKnowledgeService knowledge;
    private final PythonAiService python;
    private final ArticleReadAccess articles;
    private final KnowledgeSyncStore tasks;
    private final EmbeddingProfile profile;

    KnowledgeSearchServiceImpl(KnowledgeVectorStore store, ArticleKnowledgeService knowledge,
                               PythonAiService python, ArticleReadAccess articles, KnowledgeSyncStore tasks,
                               EmbeddingProfile profile) {
        this.store = store;
        this.knowledge = knowledge;
        this.python = python;
        this.articles = articles;
        this.tasks = tasks;
        this.profile = profile;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int indexPublishedArticle(long articleId) {
        if (articleId < 1) throw new IllegalArgumentException("文章编号非法");
        var document = knowledge.preparePublishedArticle(articleId, 900, 120);
        if (document.chunks().isEmpty()) return 0;
        var indexed = vectorize(document, 0);
        if (!stillPublished(articleId, document)) {
            throw new ResourceLimitException(409, 1, "文章正文或发布状态已变化，请重新处理");
        }
        store.write(indexed);
        return indexed.size();
    }

    /** 已发布文章写入当前代次，撤回和删除只清理。任何清理都不能波及更新的代次。 */
    boolean synchronize(long articleId, long generation, BooleanSupplier current) {
        if (!current.getAsBoolean()) return false;
        String markdown;
        try (var budget = DatabaseReadBudget.open(2)) {
            var sources = articles.publishedKnowledgeSources(Set.of(articleId));
            markdown = sources.isEmpty() ? null : Objects.toString(sources.get(0).getContent(), "");
            DatabaseReadBudget.remainingSeconds();
        }
        if (markdown == null) {
            if (!current.getAsBoolean()) return false;
            store.removeOlder(articleId, generation, true);
            return true;
        }
        var document = python.chunkMarkdown(MarkdownKnowledge.Request.forArticle(articleId, markdown, 900, 120));
        var indexed = vectorize(document, generation);
        if (!stillPublished(articleId, document) || !current.getAsBoolean()) return false;
        if (!indexed.isEmpty()) store.write(indexed);
        store.removeOlder(articleId, generation, indexed.isEmpty());
        return true;
    }

    /** 统一构造片段；受管理的代次使用独立的物理文档编号。 */
    private List<KnowledgeVectorStore.IndexedChunk> vectorize(MarkdownKnowledge.Document document, long generation) {
        var vectors = embedChunks(document.chunks());
        long indexedAt = System.currentTimeMillis();
        var indexed = new ArrayList<KnowledgeVectorStore.IndexedChunk>();
        for (int index = 0; index < document.chunks().size(); index++) {
            var chunk = document.chunks().get(index);
            indexed.add(new KnowledgeVectorStore.IndexedChunk(document.articleId(), document.contentVersion(),
                    chunkId(document.articleId(), document.contentVersion(), chunk.index()), chunk.index(),
                    chunk.text(), chunk.headings(), chunk.startLine(), chunk.endLine(), profile.model(),
                    indexedAt, vectors.get(index), generation));
        }
        return indexed;
    }

    /** 写入前复核当前发布正文与已向量化版本一致。 */
    private boolean stillPublished(long articleId, MarkdownKnowledge.Document document) {
        return document.articleId() == articleId
                && document.contentVersion().equals(publishedVersions(Set.of(articleId)).get(articleId));
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<Hit> search(String query, int topK) {
        if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > 2000
                || topK < 1 || topK > 20) throw new IllegalArgumentException("查询文本或返回数量非法");
        var vector = checkedVectors(python.embedQuery(query), 1).get(0);
        var candidates = store.nearest(vector, topK);
        Set<Long> ids = candidates.stream().map(hit -> hit.chunk().articleId()).filter(id -> id > 0)
                .collect(Collectors.toSet());
        Set<Long> managed = candidates.stream().map(KnowledgeVectorStore.Candidate::chunk)
                .filter(chunk -> chunk.articleId() > 0 && chunk.generation() > 0)
                .map(KnowledgeVectorStore.IndexedChunk::articleId).collect(Collectors.toSet());
        Map<Long, Long> applied;
        Map<Long, String> versions;
        try (var budget = DatabaseReadBudget.open(2)) {
            versions = publishedVersions(ids);
            applied = managed.isEmpty() ? Map.of() : tasks.applied(managed);
            DatabaseReadBudget.remainingSeconds();
        }
        var result = new ArrayList<Hit>();
        var seen = new HashSet<String>();
        for (var candidate : candidates) {
            var chunk = candidate.chunk();
            String version = versions.get(chunk.articleId());
            if (version == null || !version.equals(chunk.contentVersion())
                    || !chunkId(chunk.articleId(), version, chunk.chunkIndex()).equals(chunk.chunkId())
                    || chunk.chunkIndex() < 0 || chunk.content() == null || chunk.headingPath() == null || chunk.startLine() < 1
                    || chunk.endLine() < chunk.startLine()
                    || (chunk.generation() > 0 && !Objects.equals(applied.get(chunk.articleId()), chunk.generation()))
                    || !seen.add(chunk.chunkId())) continue;
            result.add(new Hit(chunk.articleId(), version, chunk.chunkId(), chunk.chunkIndex(), chunk.content(),
                    chunk.headingPath(), chunk.startLine(), chunk.endLine(), candidate.similarity()));
            if (result.size() == topK) break;
        }
        return List.copyOf(result);
    }

    /** 按 Python 的片段数和累计长度限制分批，保留输入顺序与完整代码块。 */
    private List<List<Double>> embedChunks(List<MarkdownKnowledge.Chunk> chunks) {
        var vectors = new ArrayList<List<Double>>();
        var batch = new ArrayList<String>();
        int length = 0;
        for (var chunk : chunks) {
            String text = chunk.text();
            int size = text.codePointCount(0, text.length());
            if (batch.size() == MAX_EMBEDDING_TEXTS || (!batch.isEmpty() && length + size > MAX_EMBEDDING_CHARACTERS)) {
                vectors.addAll(checkedVectors(python.embed(batch), batch.size()));
                batch.clear();
                length = 0;
            }
            batch.add(text);
            length += size;
        }
        if (!batch.isEmpty()) vectors.addAll(checkedVectors(python.embed(batch), batch.size()));
        return vectors;
    }

    /** 拒绝在同一索引中使用其他模型或维数。 */
    private List<List<Double>> checkedVectors(PythonAiService.EmbeddingBatch batch, int count) {
        if (!profile.matches(batch) || batch.vectors().size() != count) {
            throw new IllegalStateException("向量批次与知识索引不兼容");
        }
        return batch.vectors();
    }

    /** 只用数据库中当前已发布正文计算版本，缺失的候选自动跳过。 */
    private Map<Long, String> publishedVersions(Set<Long> ids) {
        var versions = new HashMap<Long, String>();
        if (ids.isEmpty()) return versions;
        try (var budget = DatabaseReadBudget.open(2)) {
            for (var article : articles.publishedKnowledgeSources(ids)) {
                versions.put(article.getId(), MarkdownKnowledge.contentVersion(Objects.toString(article.getContent(), "")));
            }
            DatabaseReadBudget.remainingSeconds();
        }
        return versions;
    }

    /** 相同文章、正文版本和片段序号使用固定编号。 */
    private String chunkId(long articleId, String version, int index) {
        return articleId + ":" + version + ":" + index;
    }
}
