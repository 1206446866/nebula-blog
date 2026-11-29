package com.nebula.api.pythonai;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "nebula.python-ai")
class PythonAiProperties {
    @Min(1) @Max(65535)
    private int port = 8095;

    @Min(100) @Max(10000)
    private int timeoutMillis = 1500;

    private String token;
    private String embeddingProvider = "mock";
}
