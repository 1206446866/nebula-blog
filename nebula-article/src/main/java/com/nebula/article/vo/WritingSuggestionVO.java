package com.nebula.article.vo;

import com.nebula.common.generation.TextGenerationModel.Usage;

import java.util.List;

public record WritingSuggestionVO(String provider, String model, String text, List<String> tags,
                                  int estimatedInputTokens, int estimatedOutputTokens, List<String> titles, Usage usage) {
    @Override
    public String toString() {
        return "WritingSuggestionVO[provider=" + provider + ", model=" + model + "]";
    }
}
