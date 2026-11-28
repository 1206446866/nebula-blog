package com.nebula.article.vo;

import java.util.List;

public record WritingSuggestionVO(String provider, String model, String text, List<String> tags,
                                  int estimatedInputTokens, int estimatedOutputTokens) {}
