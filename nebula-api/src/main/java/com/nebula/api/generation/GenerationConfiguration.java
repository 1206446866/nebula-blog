package com.nebula.api.generation;

import com.nebula.common.generation.TextGenerationModel;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 原有业务经单独验收后再接入本配置，初始化过程中不访问远端。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GenerationProperties.class)
class GenerationConfiguration {
    @Bean
    TextGenerationModel textGenerationModel(GenerationProperties properties) {
        if (properties.getProvider() == GenerationProperties.Provider.MOCK) return new MockTextGenerationModel();
        String apiKey = properties.getApiKey();
        if (apiKey == null || !apiKey.matches("[A-Za-z0-9_-]{16,256}")) {
            throw new IllegalStateException("请通过 DEEPSEEK_API_KEY 设置有效的生成服务凭据");
        }
        return new DeepSeekGenerationModel(properties, "https://api.deepseek.com");
    }
}
