package com.nebula.api.search;

import com.nebula.api.pythonai.ArticleKnowledgeService;
import com.nebula.api.pythonai.PythonAiService;
import com.nebula.article.service.ArticleReadAccess;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 显式启用后才注册知识索引服务，应用启动期间不访问 ES。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "nebula", name = {"knowledge.enabled", "python-ai.enabled"}, havingValue = "true")
@EnableConfigurationProperties(KnowledgeIndexProperties.class)
class KnowledgeSearchConfiguration {
    @Bean
    KnowledgeSearchServiceImpl knowledgeSearchService(KnowledgeIndexProperties settings, SearchProperties fullText,
            ElasticsearchGateway es, ArticleKnowledgeService knowledge, PythonAiService python, ArticleReadAccess articles,
            KnowledgeSyncStore tasks) {
        var profile = python.embeddingProfile();
        String index = profile.indexName(settings.getIndex());
        if (index.equals(fullText.getAlias())) {
            throw new IllegalArgumentException("知识索引不能与全文搜索别名同名");
        }
        return new KnowledgeSearchServiceImpl(new KnowledgeVectorStore(es, index, profile), knowledge, python, articles, tasks, profile);
    }

    @Bean
    KnowledgeSyncStore knowledgeSyncStore(SqlSessionTemplate sessions) {
        return new KnowledgeSyncStore(sessions);
    }

    @Bean
    @ConditionalOnProperty(prefix = "nebula.knowledge", name = "synchronization-enabled", havingValue = "true")
    KnowledgeSyncWorker knowledgeSyncWorker(KnowledgeSyncStore tasks, KnowledgeSearchServiceImpl knowledge) {
        return new KnowledgeSyncWorker(tasks, knowledge);
    }

    @Bean(name = "nebulaKnowledgeScheduler", destroyMethod = "shutdown")
    @ConditionalOnProperty(prefix = "nebula.knowledge", name = "synchronization-enabled", havingValue = "true")
    ThreadPoolTaskScheduler knowledgeScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("nebula-knowledge-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }
}
