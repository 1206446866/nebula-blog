package com.nebula.api.pythonai;

/** 每个预设固定供应方、模型输出形状及独立知识索引名称。 */
public enum EmbeddingProfile {
    MOCK("mock", PythonAiService.EMBEDDING_MODEL, PythonAiService.EMBEDDING_DIMENSIONS, "nebula-search-knowledge-mock-v1"),
    BGE("bge-onnx", "bge-small-zh-v1.5-onnx-int8-v1", 512, "nebula-search-knowledge-bge-small-zh-v15-int8-v1");

    private final String provider;
    private final String model;
    private final int dimensions;
    private final String indexPrefix;

    EmbeddingProfile(String provider, String model, int dimensions, String indexPrefix) {
        this.provider = provider;
        this.model = model;
        this.dimensions = dimensions;
        this.indexPrefix = indexPrefix;
    }

    public String model() {
        return model;
    }

    public int dimensions() {
        return dimensions;
    }

    /** 允许为联调指定隔离后缀，防止不同模型使用同名索引。 */
    public String indexName(String override) {
        if (override == null || override.isEmpty()) return indexPrefix;
        if (!override.matches(indexPrefix + "(?:-[a-f0-9]{12})?")) {
            throw new IllegalArgumentException("知识索引名称与向量模型不匹配");
        }
        return override;
    }

    /** 用完整的配置及响应标识核对模型身份和维数。 */
    public boolean matches(PythonAiService.EmbeddingBatch result) {
        return provider.equals(result.provider()) && model.equals(result.model()) && dimensions == result.dimensions();
    }

    /** 拒绝无法识别的向量服务配置。 */
    static EmbeddingProfile fromProvider(String configured) {
        for (var profile : values()) {
            if (profile.provider.equals(configured)) return profile;
        }
        throw new IllegalArgumentException("未知向量模型配置");
    }
}
