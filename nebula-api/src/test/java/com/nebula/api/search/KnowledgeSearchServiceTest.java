package com.nebula.api.search;

import com.nebula.api.pythonai.ArticleKnowledgeService;
import com.nebula.api.pythonai.EmbeddingProfile;
import com.nebula.api.pythonai.MarkdownKnowledge;
import com.nebula.api.pythonai.PythonAiService;
import com.nebula.article.entity.Article;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.common.exception.ResourceLimitException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.nebula.api.pythonai.PythonAiService.EMBEDDING_DIMENSIONS;
import static com.nebula.api.pythonai.PythonAiService.EMBEDDING_MODEL;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeSearchServiceTest {
    private final KnowledgeVectorStore store = mock(KnowledgeVectorStore.class);
    private final ArticleKnowledgeService knowledge = mock(ArticleKnowledgeService.class);
    private final PythonAiService python = mock(PythonAiService.class);
    private final ArticleReadAccess articles = mock(ArticleReadAccess.class);
    private final KnowledgeSyncStore tasks = mock(KnowledgeSyncStore.class);
    private final KnowledgeSearchServiceImpl service = new KnowledgeSearchServiceImpl(store, knowledge, python, articles, tasks, EmbeddingProfile.MOCK);

    @Test
    void writesStableChunkIdsInEmbeddingOrderAcrossBatches() {
        String source = "原始正文";
        String version = MarkdownKnowledge.contentVersion(source);
        var chunks = IntStream.range(0, 19)
                .mapToObj(i -> new MarkdownKnowledge.Chunk(i, "text", List.of("章节"),
                        "片段 " + i, i + 1, i + 1, false))
                .toList();
        when(knowledge.preparePublishedArticle(42, 900, 120))
                .thenReturn(new MarkdownKnowledge.Document(42, version, "markdown-chunks-v1", 900, 120, chunks));
        when(articles.publishedKnowledgeSources(Set.of(42L))).thenReturn(List.of(article(42L, source)));
        var offsets = new ArrayList<Integer>();
        var sequence = new AtomicInteger();
        when(python.embed(anyList())).thenAnswer(invocation -> {
            List<String> input = invocation.getArgument(0);
            offsets.add(input.size());
            return batch(input.stream().map(ignored -> vector(sequence.getAndIncrement())).toList());
        });
        doAnswer(invocation -> {
            List<KnowledgeVectorStore.IndexedChunk> indexed = invocation.getArgument(0);
            for (int i = 0; i < indexed.size(); i++) {
                var chunk = indexed.get(i);
                assertEquals("42:" + version + ":" + i, chunk.chunkId());
                assertEquals(i, chunk.chunkIndex());
                assertEquals(vector(i), chunk.embedding());
            }
            return null;
        }).when(store).write(anyList());
        assertEquals(19, service.indexPublishedArticle(42));
        assertEquals(List.of(16, 3), offsets);
        verify(store).write(anyList());
    }

    @Test
    void refusesWritesIfTheArticleChangesAfterEmbedding() {
        String version = MarkdownKnowledge.contentVersion("旧版本");
        when(knowledge.preparePublishedArticle(42, 900, 120)).thenReturn(new MarkdownKnowledge.Document(
                42, version, "markdown-chunks-v1", 900, 120,
                List.of(new MarkdownKnowledge.Chunk(0, "text", List.of(), "旧版本", 1, 1, false))));
        when(python.embed(List.of("旧版本"))).thenReturn(batch(List.of(vector(0))));
        when(articles.publishedKnowledgeSources(Set.of(42L))).thenReturn(List.of(article(42L, "新版本")));
        var stale = assertThrows(ResourceLimitException.class, () -> service.indexPublishedArticle(42));
        assertEquals(409, stale.getHttpStatus());
        verifyNoInteractions(store);
    }

    @Test
    void returnsOnlyCurrentPublishedHitsInRankedOrder() {
        when(python.embedQuery("缓存")).thenReturn(batch(List.of(vector(0))));
        when(store.nearest(vector(0), 2)).thenReturn(List.of(
                candidate(1L, "已撤回", 1), candidate(2L, "已编辑的旧版本", 0.99),
                candidate(3L, "有效正文", 0.9), candidate(4L, "有效补充", 0.8),
                candidate(5L, "有效但排在上限外", 0.7)));
        when(articles.publishedKnowledgeSources(Set.of(1L, 2L, 3L, 4L, 5L)))
                .thenReturn(List.of(article(2L, "新版本"), article(3L, "有效正文"), article(4L, "有效补充"),
                        article(5L, "有效但排在上限外")));
        assertEquals(List.of(3L, 4L), service.search("缓存", 2).stream().map(KnowledgeSearchService.Hit::articleId).toList());
    }

    @Test
    void rejectsUnrelatedModelBeforeContactingElastic() {
        when(python.embedQuery("缓存")).thenReturn(new PythonAiService.EmbeddingBatch(
                "mock", "other-model", EMBEDDING_DIMENSIONS, List.of(vector(0))));
        assertThrows(IllegalStateException.class, () -> service.search("缓存", 2));
        verifyNoInteractions(store, articles);
    }

    @Test
    void editOrWithdrawalDuringEmbeddingCannotWriteStaleVectors() {
        var document = document("原正文");
        when(articles.publishedKnowledgeSources(Set.of(42L))).thenReturn(List.of(article(42, "原正文")));
        when(python.chunkMarkdown(any())).thenReturn(document);
        when(python.embed(List.of("原正文"))).thenReturn(batch(List.of(vector(0))));
        var checks = new AtomicInteger();
        assertFalse(service.synchronize(42, 3, () -> checks.getAndIncrement() == 0));
        verifyNoInteractions(store);
    }

    @Test
    void withdrawalOnlyRemovesCurrentAndPreviousGenerations() {
        when(articles.publishedKnowledgeSources(Set.of(42L))).thenReturn(List.of());
        assertTrue(service.synchronize(42, 3, () -> true));
        verify(store).removeOlder(42, 3, true);
        verifyNoMoreInteractions(store);
        verifyNoInteractions(python);
    }

    @Test
    void managedWritesUseStablePhysicalIdsAndPreserveNewerGenerations() {
        String source = "当前正文";
        when(articles.publishedKnowledgeSources(Set.of(42L))).thenReturn(List.of(article(42, source)));
        when(python.chunkMarkdown(any())).thenReturn(document(source));
        when(python.embed(List.of(source))).thenReturn(batch(List.of(vector(0))));
        var expected = candidate(42L, source, 1, 6).chunk();
        doAnswer(invocation -> {
            List<KnowledgeVectorStore.IndexedChunk> chunks = invocation.getArgument(0);
            assertEquals(expected.documentId(), chunks.get(0).documentId());
            assertEquals(expected.chunkId(), chunks.get(0).chunkId());
            return null;
        }).when(store).write(anyList());
        assertTrue(service.synchronize(42, 6, () -> true));
        assertTrue(service.synchronize(42, 6, () -> true));
        var order = inOrder(store);
        order.verify(store).write(anyList());
        order.verify(store).removeOlder(42, 6, false);
        order.verify(store).write(anyList());
        order.verify(store).removeOlder(42, 6, false);
    }

    @Test
    void evenIdenticalTextMustMatchTheAppliedGenerationAndIsReturnedOnlyOnce() {
        String source = "相同正文";
        when(python.embedQuery(source)).thenReturn(batch(List.of(vector(0))));
        when(articles.publishedKnowledgeSources(Set.of(42L))).thenReturn(List.of(article(42, source)));
        when(store.nearest(vector(0), 2)).thenReturn(List.of(candidate(42L, source, 1, 7),
                candidate(42L, source, 0.9, 8), candidate(42L, source, 0.8, 8)));
        when(tasks.applied(Set.of(42L))).thenReturn(Map.of(), Map.of(42L, 8L));
        assertTrue(service.search(source, 2).isEmpty());
        assertEquals(1, service.search(source, 2).size());
    }

    @Test
    void independentProfilesCannotShareIndexNamespaces() {
        String mock = EmbeddingProfile.MOCK.indexName(null);
        String real = EmbeddingProfile.BGE.indexName(null);
        assertEquals("nebula-search-knowledge-mock-v1", mock);
        assertEquals(real + "-012345abcdef", EmbeddingProfile.BGE.indexName(real + "-012345abcdef"));
        assertThrows(IllegalArgumentException.class, () -> EmbeddingProfile.BGE.indexName(mock));
        assertThrows(IllegalArgumentException.class, () -> EmbeddingProfile.MOCK.indexName(real));
    }

    @Test
    void refusesWrongDimensionsAndDocumentModelBeforeCallingElastic() {
        var gateway = mock(ElasticsearchGateway.class);
        var real = new KnowledgeVectorStore(gateway, null, EmbeddingProfile.BGE);
        assertThrows(IllegalArgumentException.class, () -> real.nearest(vector(0), 3));
        var mockChunk = new KnowledgeVectorStore.IndexedChunk(42, "version", "id", 0, "正文",
                List.of(), 1, 1, EMBEDDING_MODEL, 1, vector(0), 0);
        assertThrows(IllegalArgumentException.class, () -> real.write(List.of(mockChunk)));
        verifyNoInteractions(gateway);
    }

    private KnowledgeVectorStore.Candidate candidate(long id, String content, double score) {
        return candidate(id, content, score, 0);
    }

    private KnowledgeVectorStore.Candidate candidate(long id, String content, double score, long generation) {
        String hash = MarkdownKnowledge.contentVersion(content);
        var chunk = new KnowledgeVectorStore.IndexedChunk(id, hash, id + ":" + hash + ":0",
                0, content, List.of(), 1, 1, EMBEDDING_MODEL, 1, null, generation);
        return new KnowledgeVectorStore.Candidate(chunk, score);
    }

    private MarkdownKnowledge.Document document(String source) {
        return new MarkdownKnowledge.Document(42, MarkdownKnowledge.contentVersion(source), "markdown-chunks-v1", 900, 120,
                List.of(new MarkdownKnowledge.Chunk(0, "text", List.of(), source, 1, 1, false)));
    }

    private Article article(long id, String content) {
        return Article.create().setId(id).setContent(content);
    }

    private PythonAiService.EmbeddingBatch batch(List<List<Double>> vectors) {
        return new PythonAiService.EmbeddingBatch("mock", EMBEDDING_MODEL, EMBEDDING_DIMENSIONS, vectors);
    }

    private List<Double> vector(int offset) {
        var vector = new ArrayList<>(Collections.nCopies(EMBEDDING_DIMENSIONS, 0.0));
        vector.set(offset, 1.0);
        return vector;
    }
}
