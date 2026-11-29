package com.nebula.api.search;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** 固定 Mock 向量索引命名空间，后缀用于隔离验证。 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "nebula.knowledge")
class KnowledgeIndexProperties {
    @NotBlank
    @Pattern(regexp = "nebula-search-knowledge-mock-v1(?:-[a-f0-9]{12})?")
    private String index = "nebula-search-knowledge-mock-v1";
}
