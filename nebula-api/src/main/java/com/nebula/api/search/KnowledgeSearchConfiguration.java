package com.nebula.api.search;

import com.nebula.api.pythonai.ArticleKnowledgeService;
import com.nebula.api.pythonai.PythonAiService;
import com.nebula.article.service.ArticleReadAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 显式启用后才注册知识索引服务，应用启动期间不访问 ES。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "nebula", name = {"knowledge.enabled", "python-ai.enabled"}, havingValue = "true")
@EnableConfigurationProperties(KnowledgeIndexProperties.class)
class KnowledgeSearchConfiguration {
    @Bean
    KnowledgeSearchService knowledgeSearchService(KnowledgeIndexProperties settings, SearchProperties fullText,
            ElasticsearchGateway es, ArticleKnowledgeService knowledge, PythonAiService python, ArticleReadAccess articles) {
        if (settings.getIndex().equals(fullText.getAlias())) {
            throw new IllegalArgumentException("知识索引不能与全文搜索别名同名");
        }
        return new KnowledgeSearchServiceImpl(new KnowledgeVectorStore(es, settings.getIndex()), knowledge, python, articles);
    }
}
