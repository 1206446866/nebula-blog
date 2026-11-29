package com.nebula.api.search;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 可选的知识索引名称覆盖，由当前向量模型验证命名空间。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "nebula.knowledge")
class KnowledgeIndexProperties {
    private String index;
}
