package com.nebula.article.service.impl;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
@Component
@ConfigurationProperties(prefix = "nebula.writing-assistant")
public class WritingAssistantProperties {
    @NotBlank @Size(max = 80)
    private String model = "mock-writing-v1";

    @Min(100) @Max(8000)
    private int timeoutMillis = 2000;
}
