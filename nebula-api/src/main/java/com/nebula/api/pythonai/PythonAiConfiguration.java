package com.nebula.api.pythonai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nebula.article.service.ArticleReadAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.regex.Pattern;

/** 仅在开发者显式启用时注册客户端，启动博客时不探测 Python。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "nebula.python-ai", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(PythonAiProperties.class)
public class PythonAiConfiguration {
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,128}");

    @Bean
    PythonAiService pythonAiService(PythonAiProperties properties, ObjectMapper json) {
        String token = properties.getToken();
        if (token == null || !TOKEN.matcher(token).matches()) {
            throw new IllegalStateException("请为 Java 辅助客户端设置有效的共享凭据");
        }
        return new PythonAiClient(properties, json);
    }

    @Bean
    ArticleKnowledgeService articleKnowledgeService(ArticleReadAccess articles, PythonAiService python) {
        return new ArticleKnowledgeServiceImpl(articles, python);
    }
}
