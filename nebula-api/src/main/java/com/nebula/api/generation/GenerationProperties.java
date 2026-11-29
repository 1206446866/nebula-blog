package com.nebula.api.generation;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;

/** 生成模型的本地配置，凭据仅从环境或配置树注入。 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "nebula.generation")
class GenerationProperties {
    enum Provider { MOCK, DEEPSEEK }

    @NotNull
    private Provider provider = Provider.MOCK;
    private String apiKey;

    @NotNull
    @Pattern(regexp = "[a-z0-9][a-z0-9.-]{0,79}")
    private String model = "deepseek-flash";

    @NotNull @DecimalMin("0.0") @DecimalMax("2.0")
    private BigDecimal temperature = new BigDecimal("0.4");

    @Min(1) @Max(4096)
    private int maxOutputTokens = 1024;

    @Min(100) @Max(120000)
    private int timeoutMillis = 12_000;

    @Min(1) @Max(4)
    private int concurrency = 2;

    @Min(1) @Max(120)
    private int requestsPerMinute = 30;
}
