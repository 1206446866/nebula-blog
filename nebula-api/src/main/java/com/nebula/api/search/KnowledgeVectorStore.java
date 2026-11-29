package com.nebula.api.search;

import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.Conflicts;
import co.elastic.clients.elasticsearch._types.mapping.DenseVectorElementType;
import co.elastic.clients.elasticsearch._types.mapping.DenseVectorIndexOptionsType;
import co.elastic.clients.elasticsearch._types.mapping.DenseVectorSimilarity;
import co.elastic.clients.elasticsearch._types.mapping.DynamicMapping;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.json.JsonData;
import com.nebula.api.pythonai.EmbeddingProfile;
import com.nebula.common.exception.ResourceLimitException;
import jakarta.json.JsonString;

import java.util.List;
import java.util.Objects;

/** 只操作独立的知识索引，连接及请求预算由现有 ES 网关管理。 */
class KnowledgeVectorStore {
    private final ElasticsearchGateway es;
    private final String index;
    private final EmbeddingProfile profile;

    KnowledgeVectorStore(ElasticsearchGateway es, String index, EmbeddingProfile profile) {
        this.es = es;
        this.profile = profile;
        this.index = profile.indexName(index);
    }

    record IndexedChunk(long articleId, String contentVersion, String chunkId, int chunkIndex, String content,
                        List<String> headingPath, int startLine, int endLine, String embeddingModel,
                        long indexedAt, List<Double> embedding, long generation) {
        String documentId() {
            return generation == 0 ? chunkId : chunkId + ":" + generation;
        }
    }

    record Candidate(IndexedChunk chunk, double similarity) {}

    /** 批量写入固定编号，同一版本可重试；任一项目失败则向调用方报告。 */
    void write(List<IndexedChunk> documents) {
        if (documents.stream().anyMatch(chunk -> !profile.model().equals(chunk.embeddingModel())
                || chunk.embedding().size() != profile.dimensions())) {
            throw new IllegalArgumentException("知识片段的向量模型或维数与索引不符");
        }
        ensureIndex();
        var operations = documents.stream().map(chunk -> BulkOperation.of(op -> op.index(request ->
                request.index(index).id(chunk.documentId()).document(chunk)))).toList();
        var response = es.execute(client -> client.bulk(request -> request.operations(operations).refresh(Refresh.WaitFor)));
        if (response.errors() || response.items().size() != documents.size()) {
            throw new ResourceLimitException(503, 2, "部分知识片段写入失败，请重试");
        }
    }

    /** 仅清理指定文章的旧代次。撤回、删除和空正文还清理当前代次。 */
    void removeOlder(long articleId, long generation, boolean includeCurrent) {
        if (!exists()) return;
        verifyMapping();
        Query older = Query.of(query -> query.range(range -> range.untyped(bound -> {
            bound.field("generation");
            return includeCurrent ? bound.lte(JsonData.of(generation)) : bound.lt(JsonData.of(generation));
        })));
        var response = es.execute(client -> client.deleteByQuery(request -> request.index(index)
                .ignoreUnavailable(true).conflicts(Conflicts.Proceed).refresh(true).scrollSize(512L)
                .timeout(timeout -> timeout.time("2s")).searchTimeout(timeout -> timeout.time("2s"))
                .query(query -> query.bool(bool -> bool
                        .filter(filter -> filter.term(term -> term.field("articleId").value(articleId)))
                        .filter(filter -> filter.bool(versions -> versions.minimumShouldMatch("1")
                                .should(older)
                                .should(legacy -> legacy.bool(missing -> missing.mustNot(
                                        field -> field.exists(exists -> exists.field("generation")))))))))));
        if (Boolean.TRUE.equals(response.timedOut()) || !response.failures().isEmpty()
                || (response.versionConflicts() != null && response.versionConflicts() > 0)) {
            throw ElasticsearchGateway.unavailable();
        }
    }

    /** 使用余弦 kNN 取得候选，返回原始余弦相似度并省略向量字段。 */
    List<Candidate> nearest(List<Double> vector, int topK) {
        if (vector.size() != profile.dimensions()) {
            throw new IllegalArgumentException("检索向量维数与知识索引不符");
        }
        if (!exists()) return List.of();
        verifyMapping();
        var query = vector.stream().map(Double::floatValue).toList();
        int count = topK * 5;
        var response = es.execute(client -> client.search(request -> request.index(index).size(count)
                .allowPartialSearchResults(false)
                .source(source -> source.filter(fields -> fields.excludes("embedding")))
                .knn(knn -> knn.field("embedding").queryVector(query).k(count).numCandidates(Math.max(64, count * 3))
                        .filter(filter -> filter.term(term -> term.field("embeddingModel").value(profile.model())))),
                IndexedChunk.class));
        if (response.timedOut() || response.shards().failed().intValue() > 0) throw ElasticsearchGateway.unavailable();
        return response.hits().hits().stream()
                .filter(hit -> hit.source() != null && hit.score() != null && Double.isFinite(hit.score())
                        && hit.source().generation() >= 0 && Objects.equals(hit.id(), hit.source().documentId())
                        && profile.model().equals(hit.source().embeddingModel()))
                .map(hit -> new Candidate(hit.source(), Math.max(-1, Math.min(1, 2 * hit.score() - 1))))
                .toList();
    }

    /** 首次手动写入时创建独立映射，重复调用只核对现存结构。 */
    private synchronized void ensureIndex() {
        if (!exists()) {
            try {
                var created = es.execute(client -> client.indices().create(request -> request.index(index)
                        .settings(settings -> settings.numberOfShards("1").numberOfReplicas("0"))
                        .mappings(mapping -> mapping.dynamic(DynamicMapping.Strict)
                                .meta("embeddingModel", JsonData.of(profile.model()))
                                .properties("articleId", field -> field.long_(number -> number))
                                .properties("generation", field -> field.long_(number -> number))
                                .properties("contentVersion", field -> field.keyword(keyword -> keyword))
                                .properties("chunkId", field -> field.keyword(keyword -> keyword))
                                .properties("chunkIndex", field -> field.integer(number -> number))
                                .properties("content", field -> field.text(text -> text.index(false)))
                                .properties("headingPath", field -> field.keyword(keyword -> keyword.index(false)))
                                .properties("startLine", field -> field.integer(number -> number))
                                .properties("endLine", field -> field.integer(number -> number))
                                .properties("embeddingModel", field -> field.keyword(keyword -> keyword))
                                .properties("indexedAt", field -> field.date(date -> date.format("epoch_millis")))
                                .properties("embedding", field -> field.denseVector(vector -> vector
                                        .elementType(DenseVectorElementType.Float).dims(profile.dimensions()).index(true)
                                        .similarity(DenseVectorSimilarity.Cosine)
                                        .indexOptions(options -> options.type(DenseVectorIndexOptionsType.Hnsw)))))));
                if (!created.acknowledged()) throw ElasticsearchGateway.unavailable();
            } catch (ResourceLimitException failure) {
                // 允许另一个应用实例先建好同名索引，随后仍检查映射。
                if (!exists()) throw failure;
            }
        }
        if (!verifyMapping()) {
            // 允许就地升级旧版知识索引，保留已有文档和逻辑片段编号。
            var updated = es.execute(client -> client.indices().putMapping(request -> request.index(index)
                    .properties("generation", field -> field.long_(number -> number))));
            if (!updated.acknowledged()) throw ElasticsearchGateway.unavailable();
        }
    }

    /** 只接受本名物理索引及匹配的模型、维数和评分方式。 */
    private boolean verifyMapping() {
        var result = es.execute(client -> client.indices().getMapping(request -> request.index(index))).result();
        var entry = result.get(index);
        if (entry != null && result.size() == 1) {
            var mapping = entry.mappings();
            var model = mapping.meta().get("embeddingModel");
            var field = mapping.properties().get("embedding");
            var generation = mapping.properties().get("generation");
            if (model != null && model.toJson() instanceof JsonString label && profile.model().equals(label.getString())
                    && field != null && field.isDenseVector()) {
                var vector = field.denseVector();
                if (Integer.valueOf(profile.dimensions()).equals(vector.dims()) && Boolean.TRUE.equals(vector.index())
                        && vector.similarity() == DenseVectorSimilarity.Cosine
                        && (vector.elementType() == null || vector.elementType() == DenseVectorElementType.Float)
                        && vector.indexOptions() != null && vector.indexOptions().type() == DenseVectorIndexOptionsType.Hnsw
                        && (generation == null || generation.isLong())) return generation != null;
            }
        }
        throw new IllegalStateException("知识索引映射与当前向量模型不一致");
    }

    /** 区分未建索引和 ES 不可用。 */
    private boolean exists() {
        return es.execute(client -> client.indices().exists(request -> request.index(index))).value();
    }
}
